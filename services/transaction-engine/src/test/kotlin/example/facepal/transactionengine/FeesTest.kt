package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.billing.FeeSchedule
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
import org.springframework.context.annotation.Import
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
import java.math.BigDecimal
import java.time.Duration
import java.util.UUID

/** Fees and the bank's revenue share, billed as a payment becomes FINAL; EX-09 and its fix (ADR-0036). */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class, FeesTest.Plans::class)
class FeesTest(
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
            LocalPostgres.register(registry, "transaction_engine_fees_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    /** The sandbox plans, except that sbka agreed growth with mer_004 and sbkb lists no plans. */
    @TestConfiguration
    class Plans {
        @Bean
        @Primary
        fun testFeeSchedule() = FeeSchedule(
            plans = mapOf("standard" to BigDecimal("1.00"), "growth" to BigDecimal("0.90"), "volume" to BigDecimal("0.75")),
            merchantPlans = mapOf("mer_001" to "standard", "mer_002" to "growth", "mer_004" to "volume"),
            shares = mapOf("sbka" to BigDecimal("20.00"), "sbkb" to BigDecimal("25.00"), "sbkc" to BigDecimal("20.00")),
            bankPlans = mapOf("sbka" to mapOf("mer_001" to "standard", "mer_004" to "growth"), "sbkb" to emptyMap()),
        )
    }

    @BeforeEach
    fun reset() = bank.reset()

    private val billFields =
        listOf(
            "fee_plan",
            "fee_rate_percent",
            "fee_status",
            "bank_fee_plan",
            "revenue_share",
            "revenue_share_percent",
            "merchant_tenant_id",
        )

    /** A payment by a customer of sbkb, credited and then reconciled. */
    private fun finalPayment(merchant: String, merchantBank: String, amount: String): String {
        clock.advance(Duration.ofMinutes(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to merchantBank,
                "merchant_id" to merchant,
                "terminal_id" to merchant.replace("mer_", "term_") + "_01",
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "br-$pay")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to pay, "status" to "CREDITED"))
        }.andExpect { status { isNoContent() } }
        mvc.post("/internal/v1/reconciliation/outcomes") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("run_id" to "rcr_fees", "final" to listOf(pay)))
        }.andExpect { status { isOk() } }
        assertEquals("FINAL", jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", pay).query(String::class.java).single())
        return pay
    }

    private fun fee(pay: String): Map<String, Any?> =
        jdbc.sql("SELECT * FROM payment_fees WHERE payment_id = :id").param("id", pay).query().singleRow()

    private fun events(pay: String, type: String): List<String> = jdbc
        .sql("SELECT payload FROM outbox WHERE topic = 'facepal.payment.v1' AND aggregate_id = :id AND event_type = :t")
        .param("id", pay)
        .param("t", type)
        .query(String::class.java)
        .list()

    private fun exception(pay: String, type: String = "EX-09"): Map<String, Any?>? = jdbc
        .sql("SELECT id, status, reason FROM exceptions WHERE payment_id = :p AND type = :t")
        .param("p", pay)
        .param("t", type)
        .query()
        .listOfRows()
        .singleOrNull()

    private fun adjust(ex: String, key: String): ResultActionsDsl = mvc.post("/internal/gateway/v1/exceptions/$ex/fixes") {
        header("X-FacePal-Tenant", "sbkb")
        header("Idempotency-Key", key)
        header("X-FacePal-Actor-Sub", "u_ops_1")
        header("X-FacePal-Actor-Base", "OPS")
        header("X-FacePal-Checker-Sub", "u_sup_1")
        header("X-FacePal-Checker-Base", "SUP")
        contentType = MediaType.APPLICATION_JSON
        content = """{"fix":"adjust_fee","reason":"bank's signed plan is growth"}"""
    }

    @Test
    fun `a reconciled payment is billed on its merchant's plan, with the payer's bank's share, in payment final`() {
        val pay = finalPayment("mer_001", "sbka", "87.50")
        val f = fee(pay)
        assertEquals("standard", f["fee_plan"])
        assertEquals("1.00", f["rate_percent"])
        assertEquals("0.88", f["fee"])
        assertEquals("25.00", f["share_percent"])
        assertEquals("0.22", f["revenue_share"])
        assertEquals("BILLED", f["status"])
        assertEquals("sbkb", f["tenant_id"])
        assertEquals("sbka", f["merchant_tenant_id"])
        assertNull(exception(pay), "the bank agreed the same plan: no EX-09")

        val final = mapper.readTree(events(pay, "PAYMENT_FINAL").single())
        assertEquals("0.88", final["fee"].asText())
        // ADR-0038: the whole bill rides on the event, for the statements in the lakehouse.
        assertEquals(
            mapOf(
                "fee_plan" to "standard",
                "fee_rate_percent" to "1.00",
                "fee_status" to "BILLED",
                "bank_fee_plan" to "standard",
                "revenue_share" to "0.22",
                "revenue_share_percent" to "25.00",
                "merchant_tenant_id" to "sbka",
            ),
            billFields.associateWith { final[it].asText() },
        )
        val sent = mapper.readTree(events(pay, "PAYMENT_SUBMITTED_TO_BANK").single())
        assertTrue(billFields.none { sent.has(it) && !sent[it].isNull }, "only billing events carry the bill")
        val facts =
            jdbc
                .sql("SELECT payload FROM merchant_notifications WHERE payment_id = :id ORDER BY seq")
                .param("id", pay)
                .query(String::class.java)
                .list()
                .map { mapper.readTree(it) }
        assertEquals("0.88", facts.single { it["status"].asText() == "FINAL" }["fee"].asText())
        assertTrue(facts.filter { it["status"].asText() != "FINAL" }.none { it.has("fee") }, "only FINAL carries the fee")
        mvc.get("/internal/gateway/v1/payments/$pay") { header("X-FacePal-Tenant", "sbkb") }.andExpect {
            status { isOk() }
            jsonPath("$.fee") { value("0.88") }
        }
        // Reconciled again (a rerun): billed once.
        payments.reconciled(pay, "sbkb")
        assertEquals(
            1,
            jdbc.sql("SELECT count(*) FROM payment_fees WHERE payment_id = :id").param("id", pay).query(Int::class.java).single(),
        )
    }

    @Test
    fun `a plan the merchant's bank lists differently raises EX-09, and adjust_fee bills it again on the bank's plan once`() {
        val pay = finalPayment("mer_004", "sbka", "200.00")
        val f = fee(pay)
        assertEquals("volume", f["fee_plan"])
        assertEquals("1.50", f["fee"])
        assertEquals("0.38", f["revenue_share"]) // 0.375, half-even
        assertEquals("growth", f["bank_fee_plan"])
        assertEquals("MISMATCH", f["status"])
        val ex = exception(pay)!!
        assertEquals("OPEN", ex["status"])
        assertEquals("fee_plan_differs", ex["reason"])
        val final = mapper.readTree(events(pay, "PAYMENT_FINAL").single())
        assertEquals("1.50", final["fee"].asText())
        assertEquals("MISMATCH", final["fee_status"].asText())
        assertEquals("growth", final["bank_fee_plan"].asText())

        val key = UUID.randomUUID().toString()
        adjust(ex["id"] as String, key).andExpect {
            status { isOk() }
            jsonPath("$.status") { value("RESOLVED") }
            jsonPath("$.fixes_applied[0]") { value("adjust_fee") }
        }
        val a = fee(pay)
        assertEquals("growth", a["fee_plan"])
        assertEquals("0.90", a["rate_percent"])
        assertEquals("1.80", a["fee"])
        assertEquals("0.45", a["revenue_share"])
        assertEquals("ADJUSTED", a["status"])
        val adjusted = mapper.readTree(events(pay, "PAYMENT_FEE_ADJUSTED").single())
        assertEquals("1.80", adjusted["fee"].asText())
        assertEquals(
            listOf("growth", "0.90", "ADJUSTED", "growth", "0.45", "25.00", "sbka"),
            billFields.map { adjusted[it].asText() },
        )

        adjust(ex["id"] as String, key).andExpect { status { isOk() } }
        assertEquals(1, events(pay, "PAYMENT_FEE_ADJUSTED").size, "a replayed fix changes nothing")
    }

    @Test
    fun `a merchant the bank lists no plan for raises EX-09, and adjust_fee is refused without changing anything`() {
        val pay = finalPayment("mer_002", "sbkb", "50.00")
        assertEquals("MISMATCH", fee(pay)["status"])
        assertEquals("0.45", fee(pay)["fee"])
        val ex = exception(pay)!!
        assertEquals("fee_plan_missing", ex["reason"])
        adjust(ex["id"] as String, UUID.randomUUID().toString()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("FEE_PLAN_UNKNOWN") }
        }
        assertEquals("OPEN", exception(pay)!!["status"])
        assertEquals("MISMATCH", fee(pay)["status"])
        assertTrue(events(pay, "PAYMENT_FEE_ADJUSTED").isEmpty())
    }
}
