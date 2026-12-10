package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.IdempotentResponses
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.BankInstruction
import example.facepal.transactionengine.payments.BankResult
import example.facepal.transactionengine.payments.EngineTimings
import example.facepal.transactionengine.payments.Handoff
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.state.State
import example.facepal.transactionengine.state.Transitions
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.File
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Stands for a process killed mid-payment: whatever the bank did stays done, the engine forgets. */
class Killed : RuntimeException("killed")

/**
 * A bank with the simulator's guarantees (one hold per payment ID whatever the retries; a
 * cancelled payment can no longer be executed) that kills its caller before or after doing the
 * work, and loses result callbacks, at random.
 */
class ChaosBank(private val random: Random, private val payments: () -> Payments) : BankConnector {
    class Account {
        var holds = 0
        var credits = 0
        var status = "NONE"
    }

    val accounts = ConcurrentHashMap<String, Account>()
    val kills = AtomicInteger()
    val lostCallbacks = AtomicInteger()
    private val callbacks = Executors.newFixedThreadPool(2)

    private fun maybeKill(p: Double) {
        if (random.nextDouble() < p) {
            kills.incrementAndGet()
            throw Killed()
        }
    }

    override fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer {
        maybeKill(0.15) // dies before the bank saw anything
        val a = accounts.computeIfAbsent(instruction.paymentId) { Account() }
        val answer =
            synchronized(a) {
                when (a.status) {
                    "NONE" ->
                        if (instruction.amount == "13.13") {
                            a.status = "DECLINED"
                        } else {
                            a.holds++ // reserve, send pacs.008; iBURAQ credits the merchant
                            a.credits++
                            a.status = "CREDITED"
                            deliver(instruction.paymentId)
                        }
                    else -> Unit // a repeat: the first answer, nothing moves
                }
                when (a.status) {
                    "DECLINED" -> BankAnswer("DECLINED", "AM04")
                    "CANCELLED" -> BankAnswer("DECLINED", "CANCELLED")
                    else -> BankAnswer("SENT")
                }
            }
        maybeKill(0.25) // dies after the bank did the work, before the answer is applied
        return answer
    }

    override fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer {
        maybeKill(0.2)
        val a = accounts[paymentId] ?: return BankAnswer("UNKNOWN_INSTRUCTION")
        return synchronized(a) { if (a.status == "CREDITED") BankAnswer("CREDITED") else BankAnswer("SENT") }
    }

    override fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer {
        maybeKill(0.2)
        val a = accounts.computeIfAbsent(paymentId) { Account() }
        return synchronized(a) {
            when (a.status) {
                "NONE" -> {
                    a.status = "CANCELLED"
                    BankAnswer("CANCELLED")
                }
                "CANCELLED" -> BankAnswer("CANCELLED")
                "DECLINED" -> BankAnswer("DECLINED", "AM04")
                else -> BankAnswer("SENT")
            }
        }
    }

    private fun deliver(paymentId: String) {
        if (random.nextDouble() < 0.4) {
            lostCallbacks.incrementAndGet()
            return
        }
        callbacks.submit {
            Thread.sleep(random.nextLong(0, 50))
            repeat(if (random.nextBoolean()) 2 else 1) { runCatching { payments().bankResult(BankResult(paymentId, status = "CREDITED")) } }
        }
    }
}

@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
class ChaosTest(
    @Autowired val payments: Payments,
    @Autowired val bank: ChaosBank,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
) {
    companion object {
        val seed = System.getenv("CHAOS_SEED")?.toLong() ?: System.nanoTime()

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_chaos")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @TestConfiguration
    class Chaos {
        @Bean
        @Primary
        fun chaosBank(payments: ObjectProvider<Payments>) = ChaosBank(Random(seed)) { payments.getObject() }

        @Bean
        @Primary
        fun fastTimings() = EngineTimings(
            submitTimeout = Duration.ofMillis(80),
            sentTimeout = Duration.ofMillis(120),
            inquiries = listOf(Duration.ofMillis(120), Duration.ofMillis(240), Duration.ofMillis(360)),
        )
    }

    @Test
    fun `killing workers mid-payment never charges twice and every payment ends`() {
        val n = 60
        val ids =
            (1..n).map { i ->
                val pay = Ids.new("pay")
                val h =
                    Handoff(
                        paymentId = pay,
                        requestId = Ids.withPrefix(pay, "rq"),
                        payerTenantId = "sbkb",
                        merchantTenantId = "sbka",
                        merchantId = "mer_001",
                        terminalId = "term_001_01",
                        amount = if (i % 10 == 0) "13.13" else "$i.00",
                        currency = "ILS",
                        sourceAccountRef = "acct_tok_$i",
                    )
                val raw = mapper.writeValueAsString(h)
                assertEquals(202, payments.accept(h, "k-$pay", IdempotentResponses.fingerprint("handoff", raw)).status)
                pay
            }

        // Four "pods" drive the same table; each kill ends the drive mid-way, as a pod kill would.
        val stop = AtomicBoolean(false)
        val pool = Executors.newFixedThreadPool(4)
        repeat(4) {
            pool.submit {
                while (!stop.get()) {
                    for (id in payments.due()) {
                        try {
                            payments.drive(id)
                        } catch (e: Killed) {
                            // the next pod picks the payment up when its timer runs out
                        } catch (e: Exception) {
                            // lock contention and the like: the timer brings it back
                        }
                    }
                    Thread.sleep(10)
                }
            }
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        fun open() = jdbc.sql("SELECT count(*) FROM payments WHERE status NOT IN ('CREDITED', 'DECLINED')").query(Int::class.java).single()
        while (open() > 0 && System.nanoTime() < deadline) Thread.sleep(50)
        stop.set(true)
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)

        val status = ids.associateWith { id ->
            jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", id).query(String::class.java).single()
        }
        val context = "seed=$seed kills=${bank.kills} lost callbacks=${bank.lostCallbacks}"
        assertEquals(
            emptyMap<String, String>(),
            status.filterValues {
                it != "CREDITED" && it != "DECLINED"
            },
            "unfinished payments, $context",
        )
        assertTrue(bank.kills.get() > 0 && bank.lostCallbacks.get() > 0, "the chaos happened, $context")
        for (id in ids) {
            val a = bank.accounts[id]
            val holds = a?.holds ?: 0
            assertTrue(holds <= 1 && (a?.credits ?: 0) <= 1, "charged twice: $id, $context")
            // Money taken if and only if the merchant was credited (design 4.5 rule 3).
            assertEquals(status[id] == "CREDITED", holds == 1, "$id is ${status[id]} with $holds holds, $context")
        }
        // Every recorded step is an allowed transition, in order.
        for (id in ids) {
            val steps =
                jdbc
                    .sql("SELECT from_status, to_status FROM payment_transitions WHERE payment_id = :id ORDER BY seq")
                    .param("id", id)
                    .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                    .list()
            steps.zipWithNext().forEach { (a, b) -> assertEquals(a.second, b.first, "$id: steps out of order, $context") }
            steps.drop(1).forEach { (from, to) ->
                assertTrue(Transitions.allowed(State.valueOf(from), State.valueOf(to)), "$id $from to $to")
            }
        }
        println("chaos: ${status.values.groupingBy { it }.eachCount()} $context")
    }
}
