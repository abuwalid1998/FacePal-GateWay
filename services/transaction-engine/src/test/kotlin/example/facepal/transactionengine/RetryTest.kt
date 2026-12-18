package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.state.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** EX-02 retries of technical rejects and the payment detail's windows (RS-04, RS-06, RS-07, ADR-0047). */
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
class RetryTest(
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
            LocalPostgres.register(registry, "transaction_engine_retry_test")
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

    private val accountRef = "acct_tok_" + UUID.randomUUID().toString().take(8)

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
                "amount" to "25.00",
                "currency" to "ILS",
                "source_account_ref" to accountRef,
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        assertEquals(State.SENT, payments.load(pay, lock = false)!!.status)
        return pay
    }

    private fun result(pay: String, status: String, reason: String?) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", UUID.randomUUID().toString())
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("payment_id" to pay, "status" to status, "reason_code" to reason))
    }.andExpect { status { isNoContent() } }

    private fun retry(
        pay: String,
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
        checker: Boolean = true,
    ): ResultActionsDsl = mvc.post("/internal/gateway/v1/payments/$pay/retries") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        header("X-FacePal-Actor-Sub", "u_ops_1")
        header("X-FacePal-Actor-Base", "OPS")
        if (checker) {
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
        }
        contentType = MediaType.APPLICATION_JSON
        content = """{"note":"iBURAQ was down"}"""
    }

    private fun detail(pay: String): Map<String, Any?> = mapper.readValue(
        mvc
            .get("/internal/gateway/v1/payments/$pay") { header("X-FacePal-Tenant", "sbkb") }
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString,
    )

    private fun ref(pay: String): String? =
        jdbc.sql("SELECT source_ref_enc FROM payments WHERE id = :id").param("id", pay).query(String::class.java).optional().orElse(null)

    private fun exception(pay: String): String = jdbc.sql(
        "SELECT status FROM exceptions WHERE payment_id = :id AND type = 'EX-02'",
    ).param("id", pay).query(String::class.java).single()

    @Test
    fun `EX-02 RS-04 a technical reject is retried once, with the same approval and end-to-end ID, and settles`() {
        val pay = sent()
        val first = bank.calls.single { it.kind == "instruct" }
        assertTrue(ref(pay) != null, "the account reference is kept until the outcome")
        result(pay, "REJECTED", "AB05")
        assertEquals(State.REJECTED, payments.load(pay, lock = false)!!.status)
        assertEquals("OPEN", exception(pay))
        val until = Instant.parse(detail(pay)["retry_until"] as String)
        assertEquals(clock.instant() + Duration.ofMinutes(30), until)

        val key = UUID.randomUUID().toString()
        val answer = mapper.readValue<Map<String, Any?>>(
            retry(pay, key).andExpect {
                status { isOk() }
            }.andReturn().response.contentAsString,
        )
        assertEquals(pay, answer["id"])
        assertEquals("SUBMITTED", answer["status"])
        assertFalse("retry_until" in answer, "retried once: no second retry")
        assertEquals("RESOLVED", exception(pay), "the exception closes when the retry is sent")
        // The same approved action again: one retry.
        retry(pay, key).andExpect { status { isOk() } }

        payments.drive(pay)
        val again = bank.calls.filter { it.kind == "instruct" }
        assertEquals(listOf("ins-$pay", "ins-$pay-r1"), again.map { it.key })
        assertEquals(first.instruction!!.endToEndId, again.last().instruction!!.endToEndId)
        assertEquals(accountRef, again.last().instruction!!.debtorAccountRef)
        assertEquals(State.SENT, payments.load(pay, lock = false)!!.status)

        // Its own inquiries: the first round's answers stay with the first instruction.
        clock.advance(Duration.ofSeconds(11))
        payments.drive(pay)
        assertEquals(State.UNKNOWN, payments.load(pay, lock = false)!!.status)
        clock.advance(Duration.ofSeconds(10))
        payments.drive(pay)
        assertEquals(listOf("inq-$pay-r1-1"), bank.calls.filter { it.kind == "inquire" }.map { it.key })

        result(pay, "CREDITED", "ACSC")
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)
        assertNull(ref(pay), "dropped once the outcome is known")
        val path = jdbc
            .sql("SELECT to_status FROM payment_transitions WHERE payment_id = :id ORDER BY seq")
            .param("id", pay)
            .query(String::class.java)
            .list()
        assertEquals(listOf("REJECTED", "SUBMITTED"), path.zipWithNext().first { it.first == "REJECTED" }.toList())
    }

    @Test
    fun `EX-02 a retry is refused for a business reject, a second time, after 30 minutes, without a checker and for another bank`() {
        val business = sent()
        result(business, "REJECTED", "AC04")
        assertNull(ref(business), "a reject that cannot be retried keeps no account reference")
        assertFalse("retry_until" in detail(business))
        retry(business).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_RETRIABLE") }
        }

        val late = sent()
        result(late, "REJECTED", "TM01")
        retry(late, checker = false).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CHECKER_REQUIRED") }
        }
        retry(late, tenant = "sbka").andExpect { status { isNotFound() } }
        clock.advance(Duration.ofMinutes(30))
        payments.drive(late)
        assertNull(ref(late), "dropped when the retry window ends")
        assertFalse("retry_until" in detail(late))
        retry(late).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RETRY_WINDOW_PASSED") }
        }

        val twice = sent()
        result(twice, "REJECTED", "AB05")
        retry(twice).andExpect { status { isOk() } }
        payments.drive(twice)
        result(twice, "REJECTED", "AB05")
        assertEquals(State.REJECTED, payments.load(twice, lock = false)!!.status)
        assertNull(ref(twice))
        assertEquals("OPEN", exception(twice), "rejected again: people look at it again")
        retry(twice).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_RETRIABLE") }
        }
        val pending = sent()
        retry(pending).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_RETRIABLE") }
        }
    }

    @Test
    fun `RS-06 RS-07 the payment detail shows the recall window, the recalls and the refunds`() {
        val pay = sent()
        assertFalse("recall_until" in detail(pay), "not credited: nothing to recall")
        result(pay, "CREDITED", "ACSC")
        val credited = clock.instant()
        val d = detail(pay)
        assertEquals(credited + Duration.ofDays(3), Instant.parse(d["recall_until"] as String))
        assertEquals(emptyList<Any>(), d["recalls"])
        assertEquals(emptyList<Any>(), d["refunds"])

        mvc.post("/internal/gateway/v1/refunds") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", "u_ops_1")
            header("X-FacePal-Actor-Base", "OPS")
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to pay, "amount" to "5.00", "currency" to "ILS"))
        }.andExpect { status { isCreated() } }
        @Suppress("UNCHECKED_CAST")
        val refunds = detail(pay)["refunds"] as List<Map<String, Any?>>
        assertEquals(listOf("5.00"), refunds.map { it["amount"] })
        assertEquals(listOf("PENDING"), refunds.map { it["status"] })

        val other = sent()
        result(other, "CREDITED", "ACSC")
        val rc = mapper.readValue<Map<String, Any?>>(
            mvc
                .post("/internal/gateway/v1/payments/$other/recalls") {
                    header("X-FacePal-Tenant", "sbkb")
                    header("Idempotency-Key", UUID.randomUUID().toString())
                    header("X-FacePal-Actor-Sub", "u_ops_1")
                    header("X-FacePal-Actor-Base", "OPS")
                    header("X-FacePal-Checker-Sub", "u_sup_1")
                    header("X-FacePal-Checker-Base", "SUP")
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"reason_code":"DUPL"}"""
                }.andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString,
        )

        @Suppress("UNCHECKED_CAST")
        val listed = detail(other)["recalls"] as List<Map<String, Any?>>
        assertEquals(listOf(rc["id"]), listed.map { it["id"] })
        assertEquals("REQUESTED", listed.single()["status"])

        clock.advance(Duration.ofDays(3))
        assertFalse("recall_until" in detail(other), "the window has passed")
    }
}
