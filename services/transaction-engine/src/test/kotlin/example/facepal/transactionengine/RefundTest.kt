package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.notify.MerchantEvents
import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.notify.PaymentFact
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.refunds.Refunds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** Records what the merchant API would receive; fails on demand. */
class RecordingMerchantEvents : MerchantEvents {
    val received = CopyOnWriteArrayList<PaymentFact>()
    var down = false

    override fun deliver(fact: PaymentFact, payloadJson: String) {
        if (down) error("merchant API down")
        received += fact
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
@AutoConfigureMockMvc
class RefundTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val refunds: Refunds,
    @Autowired val notifications: MerchantNotifications,
    @Autowired val bank: ScriptedBank,
    @Autowired val merchant: RecordingMerchantEvents,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_refunds")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun testClock() = TestClock(Instant.parse("2026-12-09T10:00:00Z"))

        @Bean
        @Primary
        fun scriptedBank() = ScriptedBank()

        @Bean
        @Primary
        fun recordingMerchantEvents() = RecordingMerchantEvents()
    }

    @BeforeEach
    fun reset() {
        bank.reset()
        merchant.received.clear()
        merchant.down = false
    }

    /** A payment of [amount] taken to CREDITED through the bank's callback. */
    fun credited(amount: String = "87.50"): String {
        val pay = Ids.new("pay", clock.now)
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
            )
        mvc
            .post("/internal/v1/payments") {
                header("Idempotency-Key", body["request_id"] as String)
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(body)
            }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        callback(pay, "CREDITED").andExpect { status { isNoContent() } }
        assertEquals("CREDITED", paymentStatus(pay))
        return pay
    }

    fun refund(
        payment: String,
        amount: String,
        key: String = UUID.randomUUID().toString(),
        merchantId: String = "mer_001",
        currency: String = "ILS",
    ): ResultActionsDsl = mvc.post("/internal/v1/refunds") {
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content =
            mapper.writeValueAsString(
                mapOf(
                    "payment_id" to payment,
                    "merchant_id" to merchantId,
                    "merchant_tenant_id" to "sbka",
                    "amount" to amount,
                    "currency" to currency,
                ),
            )
    }

    fun refundId(payment: String, amount: String): String {
        val body =
            refund(payment, amount)
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("PENDING") }
                }.andReturn()
                .response.contentAsString
        return mapper.readTree(body)["id"].asText()
    }

    fun callback(id: String, status: String) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "bank-result-$id-$status")
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("payment_id" to id, "status" to status))
    }

    fun paymentStatus(id: String): String =
        jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", id).query(String::class.java).single()

    fun refundStatus(id: String): String = refunds.load(id, lock = false)!!.status

    fun queued(payment: String): List<PaymentFact> = jdbc
        .sql("SELECT payload FROM merchant_notifications WHERE payment_id = :id ORDER BY seq, id")
        .param("id", payment)
        .query(String::class.java)
        .list()
        .map { mapper.readValue(it, PaymentFact::class.java) }

    @Test
    fun `a full refund names only the original transfer and ends the payment REFUNDED`() {
        val pay = credited()
        val e2e = jdbc.sql("SELECT end_to_end_id FROM payments WHERE id = :id").param("id", pay).query(String::class.java).single()
        val rf = refundId(pay, "87.50")
        refunds.drive(rf)
        val call = bank.calls.last()
        assertEquals("rfi-$rf", call.key)
        val ins = call.instruction!!
        assertEquals(e2e, ins.originalEndToEndId)
        assertNull(ins.debtorAccountRef, "a refund carries no account")
        assertNull(ins.creditorIban)
        assertTrue(ins.endToEndId != e2e, "the refund is a transfer of its own")
        assertEquals("SENT", refundStatus(rf))
        assertEquals("CREDITED", paymentStatus(pay), "not refunded until the money arrived")

        // Through the connector only the merchant's bank, the one instructed, may report it (ADR-0019).
        val fromBank = { tenant: String ->
            mvc.post("/v1/bank-results") {
                header("X-FacePal-Tenant", tenant)
                header("Idempotency-Key", "res-$rf")
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(mapOf("payment_id" to rf, "status" to "CREDITED"))
            }
        }
        fromBank("sbkb").andExpect { status { isNotFound() } }
        assertEquals("SENT", refundStatus(rf))
        fromBank("sbka").andExpect { status { isNoContent() } }
        callback(rf, "CREDITED").andExpect { status { isNoContent() } }
        assertEquals("COMPLETED", refundStatus(rf))
        assertEquals("REFUNDED", paymentStatus(pay))
        refund(pay, "1.00").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_REFUNDABLE") }
        }
        val facts = queued(pay)
        assertTrue(facts.any { it.kind == "REFUND_CREATED" && it.refundId == rf && it.refundAmount == "87.50" })
        assertEquals("REFUNDED", facts.last().status)
        val refundEvents =
            jdbc
                .sql("SELECT payload FROM outbox WHERE topic = 'facepal.recall_refund.v1' AND aggregate_id = :id")
                .param("id", pay)
                .query(String::class.java)
                .list()
        assertEquals(1, refundEvents.size)
        assertTrue(!refundEvents.single().contains("acct_tok"), "no account reference in events")
    }

    @Test
    fun `partial refunds may not exceed the payment and the payment stays credited until all money is back`() {
        val pay = credited()
        val first = refundId(pay, "30.00")
        refund(pay, "57.51").andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("REFUND_EXCEEDS_PAYMENT") }
        }
        val second = refundId(pay, "57.50")
        for (rf in listOf(first, second)) {
            refunds.drive(rf)
            callback(rf, "CREDITED")
        }
        assertEquals("REFUNDED", paymentStatus(pay))
    }

    @Test
    fun `refunds are checked and remembered per key`() {
        val pay = credited()
        refund(pay, "10.00", merchantId = "mer_004").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("PAYMENT_NOT_FOUND") }
        }
        refund(pay, "10.00", currency = "USD").andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("CURRENCY_MISMATCH") }
        }
        refund(pay, "0.00").andExpect { status { isBadRequest() } }
        val a = refund(pay, "10.00", key = "same-key").andReturn().response.contentAsString
        val b = refund(pay, "10.00", key = "same-key").andReturn().response.contentAsString
        assertEquals(a, b)
        assertEquals(1, jdbc.sql("SELECT COUNT(*) FROM refunds WHERE payment_id = :id").param("id", pay).query(Int::class.java).single())

        val pending = Ids.new("pay", clock.now)
        refund(pending, "1.00").andExpect { status { isNotFound() } }
    }

    @Test
    fun `an unanswered refund is cancelled at the bank and fails only when the bank confirms`() {
        val pay = credited("20.00")
        bank.onInstruct = { throw example.facepal.transactionengine.bank.BankUnavailable("timeout") }
        val rf = refundId(pay, "20.00")
        repeat(3) {
            refunds.drive(rf)
            clock.advance(Duration.ofSeconds(11))
        }
        assertEquals(3, bank.calls.count { it.key == "rfi-$rf" }, "the same key every time")
        assertEquals("PENDING", refundStatus(rf))
        bank.onCancel = { BankAnswer("CANCELLED") }
        refunds.drive(rf)
        assertEquals("FAILED", refundStatus(rf))
        assertEquals("CREDITED", paymentStatus(pay))
        // A failed refund took no money, so the amount can be refunded again.
        bank.reset()
        refundId(pay, "20.00")
    }

    @Test
    fun `every change the merchant can see is queued with its transition number and delivered at least once`() {
        val pay = credited()
        val facts = queued(pay)
        assertEquals(listOf("AUTHORISED", "SUBMITTED", "SENT", "CREDITED"), facts.map { it.status })
        assertEquals(facts.map { it.seq }, facts.map { it.seq }.sorted())
        assertEquals("APPROVED", facts.last().posResult)
        assertTrue(facts.none { mapper.writeValueAsString(it).contains("acct_tok") }, "no account reference in facts")

        merchant.down = true
        val first = facts.first().id
        notifications.deliver(first)
        val (attempts, next) =
            jdbc
                .sql("SELECT attempts, next_attempt_at FROM merchant_notifications WHERE id = :id")
                .param("id", first)
                .query { rs, _ -> rs.getInt(1) to rs.getTimestamp(2).toInstant() }
                .single()
        assertEquals(1, attempts)
        assertTrue(next > clock.instant(), "backed off")
        notifications.deliver(first) // not due yet: nothing happens
        assertEquals(0, merchant.received.size)

        merchant.down = false
        clock.advance(Duration.ofSeconds(2))
        for (id in notifications.due()) notifications.deliver(id)
        assertEquals(facts.map { it.id }, merchant.received.filter { it.paymentId == pay }.map { it.id })
        assertTrue(queued(pay).isEmpty())
    }
}
