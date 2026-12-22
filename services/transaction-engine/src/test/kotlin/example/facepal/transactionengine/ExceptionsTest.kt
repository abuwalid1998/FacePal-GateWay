package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.exceptions.Exceptions
import example.facepal.transactionengine.payments.Payments
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The exceptions queue (BRD "Problem resolution", ADR-0028): raised by the engine, worked through gateway-v1. */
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
class ExceptionsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
    @Autowired val jdbc: JdbcClient,
    @Autowired val exceptions: Exceptions,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_exceptions_test")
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

    private fun start(amount: String = "87.50"): String {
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
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        return pay
    }

    private fun result(id: String, status: String, reason: String) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "br-$id")
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("payment_id" to id, "status" to status, "reason_code" to reason))
    }.andExpect { status { isNoContent() } }

    @Suppress("UNCHECKED_CAST")
    private fun list(query: String = "", tenant: String = "sbkb"): List<Map<String, Any?>> =
        page(query, tenant)["items"] as List<Map<String, Any?>>

    private fun page(query: String, tenant: String = "sbkb"): Map<String, Any?> = mapper.readValue(
        mvc
            .get("/internal/gateway/v1/exceptions$query") { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString,
    )

    private fun of(payment: String): Map<String, Any?> = list("?payment_id=$payment&status=OPEN,IN_PROGRESS,RESOLVED,WRITTEN_OFF").single()

    private fun update(
        ex: String,
        body: Map<String, Any?>,
        key: String = UUID.randomUUID().toString(),
        actor: String? = "u_ops_1",
        base: String = "OPS",
    ): ResultActionsDsl = mvc.patch("/internal/gateway/v1/exceptions/$ex") {
        header("X-FacePal-Tenant", "sbkb")
        header("Idempotency-Key", key)
        actor?.let {
            header("X-FacePal-Actor-Sub", it)
            header("X-FacePal-Actor-Base", base)
        }
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(body)
    }

    private fun fix(
        ex: String,
        fix: String,
        maker: Pair<String, String> = "u_sup_1" to "SUP",
        checker: Pair<String, String>? = "u_sup_2" to "SUP",
        key: String = UUID.randomUUID().toString(),
        reason: String? = "customer confirmed; amount below write-off limit",
    ): ResultActionsDsl = mvc.post("/internal/gateway/v1/exceptions/$ex/fixes") {
        header("X-FacePal-Tenant", "sbkb")
        header("Idempotency-Key", key)
        header("X-FacePal-Actor-Sub", maker.first)
        header("X-FacePal-Actor-Base", maker.second)
        checker?.let {
            header("X-FacePal-Checker-Sub", it.first)
            header("X-FacePal-Checker-Base", it.second)
        }
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("fix" to fix, "reason" to reason))
    }

    private fun ResultActionsDsl.code(status: Int, code: String) = andExpect {
        status { isEqualTo(status) }
        jsonPath("$.code") { value(code) }
    }

    @Test
    fun `RS-01 EX-02 and EX-03 are raised when iBURAQ rejects, by the kind of reason code`() {
        val technical = start()
        payments.drive(technical)
        result(technical, "REJECTED", "AB05")
        val business = start()
        payments.drive(business)
        result(business, "REJECTED", "AM04")

        assertEquals("EX-02", of(technical)["type"])
        assertEquals("EX-03", of(business)["type"])
        val ex = of(business)
        assertEquals("OPEN", ex["status"])
        assertEquals("REJECTED", ex["payment_status"])
        assertEquals("AM04", ex["payment_reason_code"])
        assertEquals("87.50", ex["amount"])
        val raised = Instant.parse(ex["raised_at"] as String)
        assertEquals(
            Duration.ofMinutes(30),
            Duration.between(Instant.parse(of(technical)["raised_at"] as String), Instant.parse(of(technical)["due_at"] as String)),
        )
        assertEquals(Duration.ofHours(4), Duration.between(raised, Instant.parse(ex["due_at"] as String)))
    }

    @Test
    fun `RS-01 EX-03 when the bank declines, but not for a step-up request`() {
        bank.onInstruct = { BankAnswer("DECLINED", reasonCode = "AM04") }
        val declined = start()
        payments.drive(declined)
        assertEquals("EX-03", of(declined)["type"])

        bank.onInstruct = { BankAnswer("STEP_UP_REQUIRED") }
        val stepUp = start()
        payments.drive(stepUp)
        assertEquals(emptyList<Any>(), list("?payment_id=$stepUp"))
    }

    @Test
    fun `RS-01 EX-10 once the bank never answered and confirmed the cancellation`() {
        bank.onInstruct = { throw BankUnavailable("timeout") }
        val id = start()
        repeat(3) {
            payments.drive(id)
            clock.advance(Duration.ofSeconds(10))
        }
        payments.drive(id) // compensation: the bank cancels
        val ex = of(id)
        assertEquals("EX-10", ex["type"])
        assertEquals("BANK_TIMEOUT", ex["payment_reason_code"])
    }

    @Test
    fun `RS-01 EX-01 is raised once, however often the timer fires`() {
        val id = start()
        payments.drive(id)
        clock.advance(Duration.ofSeconds(10))
        payments.drive(id) // UNKNOWN
        repeat(6) {
            payments.drive(id)
            clock.advance(Duration.ofSeconds(20))
        }
        val all = list("?payment_id=$id")
        assertEquals(listOf("EX-01"), all.map { it["type"] })
        assertEquals(
            Duration.ofHours(1),
            Duration.between(Instant.parse(all[0]["raised_at"] as String), Instant.parse(all[0]["due_at"] as String)),
        )
    }

    @Test
    fun `BR-13 with the bank's calendar EX-08 is due at the close of the third business day, other types as before`() {
        val calendar = """{"approved_at":"2026-12-01T09:00:00Z","time_zone":"Asia/Hebron",
            "business_days":["SUN","MON","TUE","WED","THU"],"holidays":["2026-12-14"],"work_start":"08:00","work_end":"16:00"}"""
        fun put(checker: String?) = mvc.put("/internal/gateway/v1/calendars/exceptions") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", "act_calendar")
            header("X-FacePal-Actor-Sub", "u_adm1")
            checker?.let { header("X-FacePal-Checker-Sub", it) }
            contentType = MediaType.APPLICATION_JSON
            content = calendar
        }
        put(null).andExpect { status { isForbidden() } }
        put("u_adm2").andExpect { status { isOk() } }
        val before = clock.now
        try {
            clock.now = Instant.parse("2026-12-10T10:00:00Z") // a Thursday; Monday the 14th is a holiday
            val raised = clock.now
            exceptions.raise(payments.get(start().also { clock.now = raised }, "sbkb"), "EX-08")
            exceptions.raise(payments.get(start().also { clock.now = raised }, "sbkb"), "EX-07")
            exceptions.raise(payments.get(start().also { clock.now = raised }, "sbkb"), "EX-04")
            val due = list("?status=OPEN&type=EX-04,EX-07,EX-08").filter { it["raised_at"] == raised.toString() }
                .associate { it["type"] to it["due_at"] }
            assertEquals("2026-12-16T14:00:00Z", due["EX-08"], "Sunday, Tuesday, Wednesday")
            assertEquals("2026-12-13T14:00:00Z", due["EX-07"], "the end of the next business day")
            assertEquals("2026-12-10T14:00:00Z", due["EX-04"], "four hours around the clock")
        } finally {
            clock.now = before
            jdbc.sql("DELETE FROM bank_calendars").update()
        }
    }

    @Test
    fun `RS-02 the queue lists the oldest due first, filters, pages, and shows only the payer's bank`() {
        val ids = (1..3).map {
            val id = start()
            payments.drive(id)
            result(id, "REJECTED", if (it == 2) "FF01" else "AC04")
            id
        }
        val mine = list("?type=EX-02,EX-03").map { it["payment_id"] }.filter { it in ids }
        assertEquals(listOf(ids[1], ids[0], ids[2]), mine, "EX-02 is due in 30 minutes, EX-03 in 4 hours")
        assertEquals(listOf(ids[1]), list("?type=EX-02").map { it["payment_id"] }.filter { it in ids })
        assertEquals(emptyList<Any>(), list("?payment_id=${ids[0]}", tenant = "sbka"), "the merchant's bank sees nothing")

        val first = page("?type=EX-02,EX-03&limit=1")
        val second = page("?type=EX-02,EX-03&limit=1&cursor=${first["next_cursor"]}")

        @Suppress("UNCHECKED_CAST")
        val both = ((first["items"] as List<Map<String, Any?>>) + (second["items"] as List<Map<String, Any?>>)).map { it["id"] }
        assertEquals(2, both.distinct().size)
        for (bad in listOf("status=SOLVED", "type=EX-11", "limit=0", "cursor=%25%25", "payment_id=a%20b")) {
            mvc.get("/internal/gateway/v1/exceptions?$bad") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `RS-08 every change records before and after, a status change needs a reason, and a repeat changes nothing`() {
        val id = start()
        payments.drive(id)
        result(id, "REJECTED", "AM04")
        val ex = of(id)["id"] as String

        update(ex, mapOf("owner" to "u_ops_1")).andExpect { status { isOk() } }
        update(ex, mapOf("status" to "IN_PROGRESS")).code(400, "REASON_REQUIRED")
        update(ex, mapOf("status" to "WRITTEN_OFF", "reason" to "small")).code(409, "FIX_NEEDS_APPROVAL")
        update(ex, mapOf("status" to "IN_PROGRESS", "reason" to "calling the customer"), actor = null).code(403, "ACTOR_REQUIRED")
        mvc.patch("/internal/gateway/v1/exceptions/$ex") {
            header("X-FacePal-Tenant", "sbkb")
            header("X-FacePal-Actor-Sub", "u_ops_1")
            contentType = MediaType.APPLICATION_JSON
            content = "{\"owner\":\"u_ops_1\"}"
        }.code(400, "IDEMPOTENCY_KEY_REQUIRED")
        update(ex, mapOf("owner" to "u_ops_1"), actor = "u_ops_1").andExpect { status { isOk() } }

        val key = "chg-" + UUID.randomUUID()
        update(ex, mapOf("status" to "RESOLVED", "reason" to "customer notified, merchant notified"), key = key).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("RESOLVED") }
        }
        update(ex, mapOf("status" to "RESOLVED", "reason" to "customer notified, merchant notified"), key = key).andExpect {
            status { isOk() }
        }
        update(ex, mapOf("owner" to "u_ops_2")).code(409, "EXCEPTION_CLOSED")

        @Suppress("UNCHECKED_CAST")
        val history = of(id)["history"] as List<Map<String, Any?>>
        assertEquals(
            listOf(null to "OPEN", "OPEN" to "OPEN", "OPEN" to "OPEN", "OPEN" to "RESOLVED"),
            history.map { it["before_status"] to it["after_status"] },
            "the repeat added nothing",
        )
        assertNull(history[0]["actor"], "raised by the engine")
        assertEquals("u_ops_1", history.last()["actor"])
        assertEquals("customer notified, merchant notified", history.last()["reason"])
        // ADR-0038: every change is published as exception.updated, the owner and status only, never the reason.
        val updated =
            jdbc
                .sql(
                    "SELECT payload FROM outbox WHERE topic = 'facepal.exception.v1' AND event_type = 'EXCEPTION_UPDATED' " +
                        "AND aggregate_id = :p ORDER BY created_at, id",
                ).param("p", id)
                .query(String::class.java)
                .list()
                .map { mapper.readTree(it) }
        assertEquals(
            listOf("OPEN" to "u_ops_1", "OPEN" to "u_ops_1", "RESOLVED" to "u_ops_1"),
            updated.map { it["exception_status"].asText() to it["owner"].asText() },
        )
        assertTrue(
            updated.all {
                it["exception_id"].asText() == ex &&
                    it["exception_type"].asText() == "EX-03" &&
                    it["tenant_id"].asText() == "sbkb"
            },
        )
        assertTrue(updated.none { it.has("reason") }, "free text stays in the cell")
        mvc.patch("/internal/gateway/v1/exceptions/$ex") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", "k")
            header("X-FacePal-Actor-Sub", "u_ops_1")
            contentType = MediaType.APPLICATION_JSON
            content = "{\"owner\":\"u_ops_1\"}"
        }.code(404, "EXCEPTION_NOT_FOUND")
    }

    @Test
    fun `RS-03 only the fixes the type allows, a write-off by two supervisors, never by one person`() {
        val id = start()
        payments.drive(id)
        result(id, "REJECTED", "AM04")
        val ex = of(id)["id"] as String

        fix(ex, "match_reconciliation", maker = "u_ops_1" to "OPS").code(409, "FIX_NOT_ALLOWED")
        fix(ex, "write_off", maker = "u_ops_1" to "OPS").code(403, "ROLE_NOT_PERMITTED")
        fix(ex, "write_off", checker = null).code(403, "CHECKER_REQUIRED")
        fix(ex, "write_off", checker = "u_sup_1" to "SUP").code(403, "SAME_PERSON")
        fix(ex, "write_off", reason = " ").code(400, "REASON_REQUIRED")
        fix(ex, "refund_everything").code(400, "INVALID_REQUEST")

        val key = "fix-" + UUID.randomUUID()
        fix(ex, "write_off", key = key).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("WRITTEN_OFF") }
            jsonPath("$.fixes_applied[0]") { value("write_off") }
            jsonPath("$.history[1].checker") { value("u_sup_2") }
            jsonPath("$.history[1].fix") { value("write_off") }
        }
        fix(ex, "write_off", key = key).andExpect { jsonPath("$.history.length()") { value(2) } }
        fix(ex, "write_off").code(409, "EXCEPTION_CLOSED")
        assertEquals(emptyList<Any>(), list("?payment_id=$id"), "closed exceptions leave the default queue")
    }
}
