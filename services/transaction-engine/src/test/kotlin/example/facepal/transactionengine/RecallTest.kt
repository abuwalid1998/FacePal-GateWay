package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.state.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.util.UUID

/** Recalls the dashboard asks for (RS-06, BR-05, ADR-0047): camt.056 through the payer's bank. */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class)
class RecallTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val jdbc: JdbcClient,
    @Autowired val payments: Payments,
    @Autowired val recalls: Recalls,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_recall_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @BeforeEach
    fun reset() = bank.reset()

    private fun sent(): String {
        clock.advance(Duration.ofMinutes(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to "40.00",
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        return pay
    }

    private fun credited(): String {
        val pay = sent()
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "br-$pay")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to pay, "status" to "CREDITED", "reason_code" to "ACSC"))
        }.andExpect { status { isNoContent() } }
        return pay
    }

    private fun recall(
        pay: String,
        reason: String = "DUPL",
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
        checker: Boolean = true,
    ): ResultActionsDsl = mvc.post("/internal/gateway/v1/payments/$pay/recalls") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        header("X-FacePal-Actor-Sub", "u_ops_1")
        header("X-FacePal-Actor-Base", "OPS")
        if (checker) {
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
        }
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("reason_code" to reason, "note" to "customer paid twice"))
    }

    private fun get(id: String, tenant: String = "sbkb"): ResultActionsDsl = mvc.get("/internal/gateway/v1/recalls/$id") {
        header("X-FacePal-Tenant", tenant)
    }

    private fun json(r: ResultActionsDsl): Map<String, Any?> = mapper.readValue(r.andReturn().response.contentAsString)

    private fun events(pay: String): List<Map<String, Any?>> = jdbc
        .sql("SELECT payload FROM outbox WHERE topic = 'facepal.recall_refund.v1' AND aggregate_id = :id ORDER BY created_at, id")
        .param("id", pay)
        .query(String::class.java)
        .list()
        .map { mapper.readValue(it) }

    @Test
    fun `RS-06 a recall goes to the payer's bank, is asked again with the same key and an accepted answer refunds the payment`() {
        val pay = credited()
        val key = UUID.randomUUID().toString()
        val created = json(recall(pay, key = key).andExpect { status { isCreated() } })
        val id = created["id"] as String
        assertTrue(id.startsWith("rc_"))
        assertEquals("REQUESTED", created["status"])
        assertEquals("DUPL", created["reason_code"])
        assertNotNull(created["requested_at"])
        // The same approved action sent twice is one recall.
        assertEquals(created, json(recall(pay, key = key).andExpect { status { isCreated() } }))

        bank.onRecall = { BankAnswer("SENT") }
        recalls.drive(id)
        val first = bank.calls.single { it.kind == "recall" }
        assertEquals(pay, first.paymentId)
        assertEquals("rcl-$id", first.key)
        assertEquals("DUPL", first.reasonCode)
        assertEquals(payments.load(pay, lock = false)!!.endToEndId, first.originalEndToEndId)
        assertEquals("REQUESTED", json(get(id).andExpect { status { isOk() } })["status"])

        // Not asked again before a minute has passed.
        clock.advance(Duration.ofSeconds(59))
        recalls.drive(id)
        assertEquals(1, bank.calls.count { it.kind == "recall" })

        bank.onRecall = { BankAnswer("ACCEPTED") }
        clock.advance(Duration.ofSeconds(1))
        recalls.drive(id)
        assertEquals(listOf("rcl-$id", "rcl-$id"), bank.calls.filter { it.kind == "recall" }.map { it.key })
        val answered = json(get(id).andExpect { status { isOk() } })
        assertEquals("ACCEPTED", answered["status"])
        assertNotNull(answered["answered_at"])
        assertEquals(State.REFUNDED, payments.load(pay, lock = false)!!.status)
        assertEquals(listOf("RECALL_REQUESTED", "RECALL_ANSWERED"), events(pay).map { it["type"] })
        assertEquals(id, events(pay).last()["recall_id"])

        // A late copy of the answer changes nothing.
        recalls.drive(id)
        assertEquals(2, bank.calls.count { it.kind == "recall" })
    }

    @Test
    fun `RS-06 a refused or declined recall records the bank's answer and leaves the payment credited`() {
        val pay = credited()
        val declined = json(recall(pay).andExpect { status { isCreated() } })["id"] as String
        bank.onRecall = { BankAnswer("DECLINED", "NARR") }
        recalls.drive(declined)
        val d = json(get(declined))
        assertEquals("REJECTED", d["status"])
        assertEquals("NARR", d["answer_code"])
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)

        // Answered, so a new recall may be asked for.
        val refused = json(recall(pay, reason = "FRAD").andExpect { status { isCreated() } })["id"] as String
        bank.onRecall = { BankAnswer("REJECTED", "CUST") }
        recalls.drive(refused)
        val r = json(get(refused))
        assertEquals("REJECTED", r["status"])
        assertEquals("CUST", r["answer_code"])
        assertEquals("FRAD", r["reason_code"])
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)
    }

    @Test
    fun `RS-06 BR-05 a recall is refused outside the 3-day window, before crediting, twice at once and for another bank`() {
        val unsettled = sent()
        recall(unsettled).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_RECALLABLE") }
        }

        val late = credited()
        clock.advance(Duration.ofDays(3).plusSeconds(1))
        recall(late).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECALL_WINDOW_PASSED") }
        }

        val pay = credited()
        recall(pay, checker = false).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CHECKER_REQUIRED") }
        }
        recall(pay, reason = "OTHR").andExpect { status { isBadRequest() } }
        recall(pay, tenant = "sbka").andExpect { status { isNotFound() } }
        val open = json(recall(pay).andExpect { status { isCreated() } })["id"] as String
        recall(pay).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECALL_EXISTS") }
        }
        get(open, tenant = "sbka").andExpect { status { isNotFound() } }
        get("rc_01JF8Q2K9D4X7M5N3P2R6S8T0Z").andExpect { status { isNotFound() } }

        // While a recall is open the money may come back that way: no refund on top of it.
        mvc.post("/internal/gateway/v1/refunds") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", "u_ops_1")
            header("X-FacePal-Actor-Base", "OPS")
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to pay, "amount" to "1.00", "currency" to "ILS"))
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECALL_OPEN") }
        }
        assertTrue(bank.calls.none { it.kind == "recall" }, "nothing reaches the bank before the worker sends it")

        // And no recall while a refund is on its way: the money would come back twice.
        val refunding = credited()
        mvc.post("/internal/gateway/v1/refunds") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", "u_ops_1")
            header("X-FacePal-Actor-Base", "OPS")
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to refunding, "amount" to "1.00", "currency" to "ILS"))
        }.andExpect { status { isCreated() } }
        recall(refunding).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REFUND_IN_PROGRESS") }
        }
    }

    @Test
    fun `RS-06 a recall the bank never answers is asked at growing intervals and expires after 7 days`() {
        val pay = credited()
        val id = json(recall(pay).andExpect { status { isCreated() } })["id"] as String
        bank.onRecall = { BankAnswer("SENT") }
        val start = clock.instant()
        val askedAt = mutableListOf<Duration>()
        repeat(7 * 24 * 12 + 40) {
            val before = bank.calls.count { it.kind == "recall" }
            recalls.drive(id)
            if (bank.calls.count { it.kind == "recall" } > before) askedAt += Duration.between(start, clock.instant())
            clock.advance(Duration.ofMinutes(1))
            if (askedAt.size >= 4) clock.advance(Duration.ofMinutes(4))
        }
        assertEquals(listOf(0L, 1L, 6L, 21L), askedAt.take(4).map { it.toMinutes() })
        assertTrue(askedAt.zipWithNext().drop(3).all { (a, b) -> b - a >= Duration.ofHours(1) }, "at most hourly after 15 minutes")
        assertTrue(askedAt.last() < Duration.ofDays(7))
        val expired = json(get(id))
        assertEquals("EXPIRED", expired["status"])
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)
        assertEquals("RECALL_ANSWERED", events(pay).last()["type"])
    }
}
