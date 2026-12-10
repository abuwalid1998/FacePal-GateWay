package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.BankInstruction
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.payments.Payments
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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

class TestClock(var now: Instant) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now

    fun advance(d: Duration) {
        now = now.plus(d)
    }
}

/** A bank whose answers each test scripts; it records every call with its idempotency key. */
class ScriptedBank : BankConnector {
    data class Call(val kind: String, val paymentId: String, val key: String, val instruction: BankInstruction? = null)

    val calls = CopyOnWriteArrayList<Call>()
    var onInstruct: (BankInstruction) -> BankAnswer = { BankAnswer("SENT") }
    var onInquire: (String) -> BankAnswer = { BankAnswer("SENT") }
    var onCancel: (String) -> BankAnswer = { BankAnswer("CANCELLED") }

    override fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer {
        calls += Call("instruct", instruction.paymentId, idempotencyKey, instruction)
        return onInstruct(instruction)
    }

    override fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer {
        calls += Call("inquire", paymentId, idempotencyKey)
        return onInquire(paymentId)
    }

    override fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer {
        calls += Call("cancel", paymentId, idempotencyKey)
        return onCancel(paymentId)
    }

    fun reset() {
        calls.clear()
        onInstruct = { BankAnswer("SENT") }
        onInquire = { BankAnswer("SENT") }
        onCancel = { BankAnswer("CANCELLED") }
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
class EngineTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_test")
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
    }

    @BeforeEach
    fun reset() = bank.reset()

    fun handoff(amount: String = "87.50", ref: String = "acct_tok_" + UUID.randomUUID().toString().take(8)): Map<String, Any?> {
        val pay = Ids.new("pay", clock.now)
        return mapOf(
            "payment_id" to pay,
            "request_id" to Ids.withPrefix(pay, "rq"),
            "payer_tenant_id" to "sbkb",
            "merchant_tenant_id" to "sbka",
            "merchant_id" to "mer_001",
            "terminal_id" to "term_001_01",
            "amount" to amount,
            "currency" to "ILS",
            "source_account_ref" to ref,
            "device_id" to "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B",
            "step_up_confirmed" to false,
        )
    }

    fun accept(body: Map<String, Any?>, key: String = body["request_id"] as String): ResultActionsDsl = mvc.post("/internal/v1/payments") {
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(body)
    }

    fun start(body: Map<String, Any?> = handoff()): String {
        accept(body).andExpect {
            status { isAccepted() }
            jsonPath("$.status") { value("AUTHORISED") }
        }
        return body["payment_id"] as String
    }

    fun status(id: String): String =
        jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", id).query(String::class.java).single()

    fun path(id: String): List<String> = jdbc
        .sql("SELECT to_status FROM payment_transitions WHERE payment_id = :id ORDER BY seq")
        .param("id", id)
        .query(String::class.java)
        .list()

    fun events(id: String): List<String> = jdbc
        .sql("SELECT event_type FROM outbox WHERE aggregate_id = :id ORDER BY created_at, id")
        .param("id", id)
        .query(String::class.java)
        .list()

    /**
     * Events per database transaction, in commit order. Rows of one transaction share
     * `created_at` (PostgreSQL's now() is the transaction start); Debezium publishes them in
     * write order, which SQL cannot see, so within a transaction only the set is compared.
     */
    fun eventsByTransaction(id: String): List<Set<String>> = jdbc
        .sql("SELECT created_at, event_type FROM outbox WHERE aggregate_id = :id ORDER BY created_at")
        .param("id", id)
        .query { rs, _ -> rs.getTimestamp(1) to rs.getString(2) }
        .list()
        .groupBy({ it.first }, { it.second })
        .values
        .map { it.toSet() }

    fun callback(id: String, status: String, reason: String? = null) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "bank-result-$id-$status")
        contentType = MediaType.APPLICATION_JSON
        content =
            mapper.writeValueAsString(
                mapOf("payment_id" to id, "status" to status, "reason_code" to reason).filterValues {
                    it != null
                },
            )
    }

    fun drive(id: String) = payments.drive(id)

    @Test
    fun `a payment runs from authorised to credited, once`() {
        val body = handoff()
        val id = start(body)
        drive(id)
        assertEquals("SENT", status(id))
        val instruction = bank.calls.single().instruction!!
        assertEquals(body["source_account_ref"], instruction.debtorAccountRef, "the bank gets the reference, decrypted")
        assertEquals("PS87SBKA000000000000000900001", instruction.creditorIban)
        assertEquals("SBKAPS22", instruction.creditorBic)
        assertEquals("87.50", instruction.amount)
        assertEquals("ins-$id", bank.calls.single().key)
        val stored = jdbc.sql("SELECT source_ref_enc FROM payments WHERE id = :id").param("id", id).query(String::class.java).optional()
        assertTrue(stored.isEmpty, "the reference is dropped once the bank has the instruction")
        callback(id, "CREDITED").andExpect { status { isNoContent() } }
        callback(id, "CREDITED").andExpect { status { isNoContent() } } // a repeat is a no-op
        assertEquals("CREDITED", status(id))
        assertEquals(listOf("CREATED", "AUTHORISED", "SUBMITTED", "SENT", "CREDITED"), path(id))
        assertEquals(
            listOf(setOf("PAYMENT_SUBMITTED_TO_BANK"), setOf("BANK_ACCEPTED"), setOf("IBURAQ_ACCEPTED")),
            eventsByTransaction(id),
        )
        mvc.get("/v1/payments/$id") { header("X-FacePal-Tenant", "sbka") }.andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CREDITED") }
            jsonPath("$.pos_result") { value("APPROVED") }
            jsonPath("$.amount") { value("87.50") }
        }
        mvc.get("/v1/payments/$id") { header("X-FacePal-Tenant", "sbkc") }.andExpect { status { isNotFound() } }
        val payloads = jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :id").param("id", id).query(String::class.java).list()
        assertTrue(payloads.none { it.contains(body["source_account_ref"] as String) }, "events carry no account reference")
    }

    @Test
    fun `a hand-over is taken once`() {
        val body = handoff()
        start(body)
        accept(body).andExpect { status { isAccepted() } } // same key: the first answer
        accept(body + ("amount" to "1.00")).andExpect { status { isConflict() } } // same key, other body
        accept(body, key = UUID.randomUUID().toString()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_EXISTS") }
        }
        accept(handoff() + ("merchant_tenant_id" to "sbkc")).andExpect { status { isUnprocessableEntity() } }
        accept(handoff() + ("amount" to "87.5")).andExpect { status { isBadRequest() } }
        accept(handoff() + ("source_account_ref" to "")).andExpect { status { isBadRequest() } }
    }

    @Test
    fun `the bank declines before money moves`() {
        bank.onInstruct = { BankAnswer("DECLINED", "AM04") }
        val id = start()
        drive(id)
        assertEquals("DECLINED", status(id))
        assertEquals(listOf(setOf("PAYMENT_SUBMITTED_TO_BANK"), setOf("BANK_REJECTED", "PAYMENT_DECLINED")), eventsByTransaction(id))
        mvc.get("/v1/payments/$id") { header("X-FacePal-Tenant", "sbkb") }.andExpect {
            jsonPath("$.reason_code") { value("AM04") }
            jsonPath("$.pos_result") { value("DECLINED") }
            jsonPath("$.customer_message") { value("Not enough money in the account. Pick another account or pay another way.") }
        }
        bank.onInstruct = { BankAnswer("STEP_UP_REQUIRED", "FACEPAL_LIMIT") }
        val big = start(handoff(amount = "650.00"))
        drive(big)
        assertEquals("DECLINED", status(big))
    }

    @Test
    fun `a bank that does not answer is asked again with the same key`() {
        bank.onInstruct = { throw BankUnavailable("timeout") }
        val id = start()
        drive(id)
        assertEquals("SUBMITTED", status(id))
        drive(id) // not due yet: nothing happens
        assertEquals(1, bank.calls.size)
        clock.advance(Duration.ofSeconds(10))
        bank.onInstruct = { BankAnswer("SENT") }
        drive(id)
        assertEquals("SENT", status(id))
        assertEquals(listOf("ins-$id", "ins-$id"), bank.calls.map { it.key })
        assertEquals(bank.calls[0].instruction, bank.calls[1].instruction, "the retry is the same instruction")
        assertEquals(listOf("CREATED", "AUTHORISED", "SUBMITTED", "SUBMITTED", "SENT"), path(id))
    }

    @Test
    fun `after three unanswered attempts the bank cancels before anything is declined`() {
        bank.onInstruct = { throw BankUnavailable("timeout") }
        val id = start()
        repeat(3) {
            drive(id)
            clock.advance(Duration.ofSeconds(10))
        }
        drive(id) // compensation
        assertEquals("cancel", bank.calls.last().kind)
        assertEquals("cxl-$id", bank.calls.last().key)
        assertEquals("DECLINED", status(id))
        mvc.get("/v1/payments/$id") { header("X-FacePal-Tenant", "sbkb") }.andExpect { jsonPath("$.reason_code") { value("BANK_TIMEOUT") } }

        // If the bank did send it after all, the payment follows the money instead.
        bank.reset()
        bank.onInstruct = { throw BankUnavailable("timeout") }
        bank.onCancel = { BankAnswer("SENT") }
        val late = start()
        repeat(3) {
            drive(late)
            clock.advance(Duration.ofSeconds(10))
        }
        drive(late)
        assertEquals("SENT", status(late))
    }

    @Test
    fun `an unknown outcome is resolved by pacs_028 at 10, 30 and 60 seconds`() {
        val id = start()
        drive(id)
        clock.advance(Duration.ofSeconds(10))
        drive(id) // no pacs.002 within 10 s
        assertEquals("UNKNOWN", status(id))
        drive(id) // first inquiry, 10 s after sending
        assertEquals("UNKNOWN", status(id))
        clock.advance(Duration.ofSeconds(5))
        drive(id) // not due
        clock.advance(Duration.ofSeconds(15))
        bank.onInquire = { BankAnswer("CREDITED") }
        drive(id) // second inquiry, 30 s after sending
        assertEquals("CREDITED", status(id))
        assertEquals(listOf("inq-$id-1", "inq-$id-2"), bank.calls.filter { it.kind == "inquire" }.map { it.key })
        // SENT, UNKNOWN after 10 s, UNKNOWN again when inquiry 1 says "pending", CREDITED by inquiry 2.
        assertEquals(listOf("CREATED", "AUTHORISED", "SUBMITTED", "SENT", "UNKNOWN", "UNKNOWN", "CREDITED"), path(id))
        assertTrue("IBURAQ_STATUS_UNKNOWN" in events(id))
    }

    @Test
    fun `three unanswered inquiries raise EX-01 and a late result still settles`() {
        val id = start()
        drive(id)
        clock.advance(Duration.ofSeconds(10))
        drive(id)
        drive(id) // inquiry 1
        clock.advance(Duration.ofSeconds(20))
        drive(id) // inquiry 2
        clock.advance(Duration.ofSeconds(30))
        drive(id) // inquiry 3
        clock.advance(Duration.ofSeconds(10))
        drive(id) // EX-01
        assertEquals("UNKNOWN", status(id))
        assertEquals(3, bank.calls.count { it.kind == "inquire" })
        assertEquals(1, events(id).count { it == "EXCEPTION_RAISED" })
        val next = jdbc.sql("SELECT next_action_at FROM payments WHERE id = :id").param("id", id).query(java.sql.Timestamp::class.java)
        assertNull(next.optional().orElse(null), "people take over; no more automatic inquiries")
        callback(id, "REJECTED", "AC04").andExpect { status { isNoContent() } }
        assertEquals("REJECTED", status(id))
    }

    @Test
    fun `an inquiry the bank does not answer is asked again and EX-01 comes by time`() {
        val id = start()
        drive(id)
        clock.advance(Duration.ofSeconds(10))
        drive(id) // UNKNOWN
        bank.onInquire = { throw BankUnavailable("down") }
        repeat(7) {
            drive(id)
            clock.advance(Duration.ofSeconds(10))
        }
        // 80 s after sending: no inquiry answered, so none is counted, but people are told.
        assertEquals(listOf("inq-$id-1"), bank.calls.filter { it.kind == "inquire" }.map { it.key }.distinct())
        assertEquals(1, events(id).count { it == "EXCEPTION_RAISED" })
        bank.onInquire = { BankAnswer("CREDITED") }
        drive(id)
        assertEquals("CREDITED", status(id))
    }

    @Test
    fun `a result that overtakes the instruction answer is applied in order`() {
        val id = start()
        bank.onInstruct = { i ->
            // The bank's callback arrives while the engine still waits for the instruction answer.
            Thread { callback(i.paymentId, "CREDITED") }.apply { start() }.join(2000)
            BankAnswer("SENT")
        }
        drive(id)
        assertEquals("CREDITED", status(id))
        assertEquals(listOf("CREATED", "AUTHORISED", "SUBMITTED", "SENT", "CREDITED"), path(id))
    }

    fun connectorResult(id: String, tenant: String, key: String? = "res-$id") = mvc.post("/v1/bank-results") {
        header("X-FacePal-Tenant", tenant)
        key?.let { header("Idempotency-Key", it) }
        contentType = MediaType.APPLICATION_JSON
        content = """{"payment_id":"$id","status":"CREDITED"}"""
    }

    // ADR-0019: only the bank that was instructed (the payer's) may report the result.
    @Test
    fun `a bank result through the connector counts only from the instructed bank`() {
        val id = start()
        drive(id)
        connectorResult(id, "sbka").andExpect { status { isNotFound() } }
        connectorResult(id, "sbkb", key = null).andExpect { status { isBadRequest() } }
        assertEquals("SENT", status(id))
        connectorResult(id, "sbkb").andExpect { status { isNoContent() } }
        assertEquals("CREDITED", status(id))
        connectorResult(id, "sbkb").andExpect { status { isNoContent() } }
        connectorResult("pay_bad", "sbkb").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `results for unknown payments or other transfers are refused`() {
        callback("pay_01JF8Q2K9D4X7M5N3P2R6S8T0Z", "CREDITED").andExpect { status { isNotFound() } }
        val id = start()
        drive(id)
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "bank-result-x")
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment_id":"$id","end_to_end_id":"FPL20261209000000XX","status":"CREDITED"}"""
        }.andExpect { status { isConflict() } }
        callback(id, "PAID").andExpect { status { isBadRequest() } }
        assertEquals("SENT", status(id))
    }
}
