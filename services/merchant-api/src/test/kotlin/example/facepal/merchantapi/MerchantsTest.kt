package example.facepal.merchantapi

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import example.facepal.merchantapi.downstream.Answer
import example.facepal.merchantapi.payments.MerchantPayments
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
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
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** gateway-v1 Merchants (ME-01 to ME-03, ADR-0044), as gateway-api forwards them. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "merchant-api.worker.enabled=false"])
@AutoConfigureMockMvc
class MerchantsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val requests: FakeRequests,
    @Autowired val payments: MerchantPayments,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "merchant_api_merchants")
            val root = System.getProperty("facepal.root")
            registry.add("merchant-api.tenants-dir") { File(root, "tenants").path }
            registry.add("merchant-api.seed-merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }

        const val BASE = "/internal/gateway/v1"
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun testClock() = TestClock(Instant.parse("2026-12-09T10:00:00Z"))

        @Bean
        @Primary
        fun fakeRequests(clock: TestClock) = FakeRequests(clock)

        @Bean
        @Primary
        fun fakeEngine() = FakeEngine()

        @Bean
        @Primary
        fun fakeNotifications() = FakeNotifications()
    }

    @BeforeEach
    fun setUp() {
        requests.calls.clear()
        requests.onCancel = { Answer(200, """{"status":"CANCELLED"}""") }
        for (m in listOf("mer_001", "mer_004")) {
            mvc
                .post("/internal/v1/sandbox/merchants/$m/keys") {
                    header("Idempotency-Key", UUID.randomUUID().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"webhook_url":"https://merchant.example/hooks"}"""
                }.andExpect { status { isCreated() } }
        }
    }

    fun MockHttpServletRequestDsl.asStaff(tenant: String = "sbka", actor: String? = "u_fra", checker: String? = null) {
        header("X-FacePal-Tenant", tenant)
        actor?.let {
            header("X-FacePal-Actor-Sub", it)
            header("X-FacePal-Actor-Base", "FRA")
        }
        checker?.let {
            header("X-FacePal-Checker-Sub", it)
            header("X-FacePal-Checker-Base", "FRM")
        }
    }

    fun read(path: String, tenant: String = "sbka"): JsonNode = mapper.readTree(
        mvc
            .get("$BASE$path") { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString,
    )

    fun create(merchant: String, terminal: String, amount: String = "87.50"): ResultActionsDsl = mvc.post("/v1/payment-requests") {
        header("X-FacePal-Tenant", "sbka")
        header("X-FacePal-Caller", "merchant")
        header("X-FacePal-Client", "mer.sbka.$merchant")
        header("Idempotency-Key", UUID.randomUUID().toString())
        contentType = MediaType.APPLICATION_JSON
        content = """{"terminal_id":"$terminal","amount":"$amount","currency":"ILS","order_reference":"ORD-1"}"""
    }

    fun created(merchant: String = "mer_001", terminal: String = "term_001_01", amount: String = "87.50"): Pair<String, String> {
        val node = mapper.readTree(
            create(merchant, terminal, amount).andExpect {
                status { isCreated() }
            }.andReturn().response.contentAsString,
        )
        return node["id"].asText() to node["payment_id"].asText()
    }

    fun fact(
        rq: String,
        pay: String,
        seq: Int,
        status: String,
        pos: String,
        kind: String = "PAYMENT_STATUS",
        extra: Map<String, Any?> = emptyMap(),
    ) {
        val id = Ids.new("ntf", clock.instant())
        val body =
            mapOf(
                "id" to id,
                "kind" to kind,
                "payment_id" to pay,
                "request_id" to rq,
                "merchant_id" to "mer_001",
                "merchant_tenant_id" to "sbka",
                "seq" to seq,
                "status" to status,
                "pos_result" to pos,
                "amount" to "87.50",
                "currency" to "ILS",
                "occurred_at" to clock.instant().toString(),
            ) + extra
        mvc
            .post("/internal/v1/payment-events") {
                header("Idempotency-Key", id)
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(body)
            }.andExpect { status { is2xxSuccessful() } }
    }

    fun suspend(
        merchant: String,
        key: String = UUID.randomUUID().toString(),
        actor: String? = "u_fra",
        checker: String? = "u_frm",
    ): ResultActionsDsl = mvc.post("$BASE/merchants/$merchant/suspensions") {
        asStaff(actor = actor, checker = checker)
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content = """{"reason":"refund pattern under review"}"""
    }

    fun reinstate(merchant: String, suspension: String, checker: String? = "u_frm"): ResultActionsDsl =
        mvc.delete("$BASE/merchants/$merchant/suspensions/$suspension") { asStaff(checker = checker) }

    @Test
    fun `ME-01 the bank sees its own merchants by name, with category, fee plan, masked account and terminals`() {
        val page = read("/merchants")
        val ids = page["items"].map { it["id"].asText() }
        assertEquals(listOf("mer_004", "mer_001"), ids, "sbka's merchants, by name")
        val grocery = page["items"][1]
        assertEquals("Sandbox Corner Grocery Ramallah", grocery["name"].asText())
        assertEquals("5411", grocery["category_code"].asText())
        assertEquals("standard", grocery["fee_plan"].asText())
        assertEquals("…0001", grocery["masked_account"].asText())
        assertEquals(2, grocery["terminals"].asInt())
        assertTrue(grocery.has("onboarded_at"))
        assertFalse(page.toString().contains("PS87SBKA"), "never the IBAN")

        assertEquals(listOf("mer_001"), read("/merchants?q=grocery")["items"].map { it["id"].asText() })
        assertEquals(listOf("mer_002", "mer_005"), read("/merchants", tenant = "sbkb")["items"].map { it["id"].asText() }.sorted())

        val first = read("/merchants?limit=1")
        assertEquals(listOf("mer_004"), first["items"].map { it["id"].asText() })
        val next = first["next_cursor"].asText()
        val second = read("/merchants?limit=1&cursor=$next")
        assertEquals(listOf("mer_001"), second["items"].map { it["id"].asText() })
        assertTrue(second["next_cursor"] == null || second["next_cursor"].isNull)

        mvc.get("$BASE/merchants?limit=0") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isBadRequest() } }
        mvc.get("$BASE/merchants?status=GONE") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `ME-02 the detail counts the last 30 days by status and lists refunds, and another bank's merchant is not found`() {
        val before = read("/merchants/mer_001")["payment_counts"]
        val (rq, pay) = created()
        created()
        fact(rq, pay, 3, "CREDITED", "APPROVED")
        fact(
            rq,
            pay,
            4,
            "CREDITED",
            "APPROVED",
            kind = "REFUND_CREATED",
            extra = mapOf(
                "refund_id" to "rf_ME02",
                "refund_amount" to "30.00",
                "refund_status" to "PENDING",
            ),
        )
        fact(
            rq,
            pay,
            4,
            "CREDITED",
            "APPROVED",
            kind = "REFUND_CREATED",
            extra = mapOf(
                "refund_id" to "rf_ME02",
                "refund_amount" to "30.00",
                "refund_status" to "PENDING",
            ),
        )

        val m = read("/merchants/mer_001")
        val counts = m["payment_counts"]
        assertEquals((before["CREDITED"]?.asInt() ?: 0) + 1, counts["CREDITED"].asInt())
        assertEquals((before["CREATED"]?.asInt() ?: 0) + 1, counts["CREATED"].asInt())
        val refunds = m["recent_refunds"].filter { it["refund_id"].asText() == "rf_ME02" }
        assertEquals(1, refunds.size, "a repeated fact records the refund once")
        assertEquals("30.00", refunds[0]["amount"].asText())
        assertEquals("ILS", refunds[0]["currency"].asText())
        assertEquals(pay, refunds[0]["payment_id"].asText())
        assertEquals("ACTIVE", m["status"].asText())
        assertTrue(m["suspensions"].isEmpty)

        mvc.get("$BASE/merchants/mer_001") { header("X-FacePal-Tenant", "sbkb") }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("MERCHANT_NOT_FOUND") }
        }
    }

    @Test
    fun `ME-02 the merchant's payments are listed newest first, filtered by status and dates, page by page`() {
        clock.advance(Duration.ofDays(1))
        val from = clock.instant()
        val (rq1, pay1) = created(amount = "10.00")
        clock.advance(Duration.ofSeconds(5))
        val (rq2, _) = created(amount = "20.00")
        fact(rq1, pay1, 3, "CREDITED", "APPROVED")

        val all = read("/merchants/mer_001/payments?from=$from")["items"]
        assertEquals(listOf(rq2, rq1), all.map { it["request_id"].asText() })
        val one = all[1]
        assertEquals("10.00", one["amount"].asText())
        assertEquals("ILS", one["currency"].asText())
        assertEquals("CREDITED", one["status"].asText())
        assertEquals("term_001_01", one["terminal_id"].asText())

        assertEquals(listOf(rq1), read("/merchants/mer_001/payments?from=$from&status=CREDITED")["items"].map { it["request_id"].asText() })
        assertEquals(
            listOf(rq1),
            read("/merchants/mer_001/payments?from=$from&to=${from.plusSeconds(1)}")["items"].map {
                it["request_id"].asText()
            },
        )

        val first = read("/merchants/mer_001/payments?from=$from&limit=1")
        assertEquals(listOf(rq2), first["items"].map { it["request_id"].asText() })
        val second = read("/merchants/mer_001/payments?from=$from&limit=1&cursor=${first["next_cursor"].asText()}")
        assertEquals(listOf(rq1), second["items"].map { it["request_id"].asText() })

        mvc.get("$BASE/merchants/mer_001/payments") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isNotFound() } }
        mvc.get("$BASE/merchants/mer_001/payments?status=PAID") {
            header("X-FacePal-Tenant", "sbka")
        }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `ME-03 a suspension needs a different checker, cancels waiting requests and refuses new ones at once`() {
        val (rq, pay) = created("mer_004", "term_004_01")

        suspend("mer_004", actor = null).andExpect { status { isForbidden() } }
        suspend("mer_004", checker = null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CHECKER_REQUIRED") }
        }
        suspend("mer_004", checker = "u_fra").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MAKER_CANNOT_APPROVE") }
        }

        val key = UUID.randomUUID().toString()
        val body = suspend("mer_004", key).andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val s = mapper.readTree(body)
        assertEquals("mer_004", s["merchant_id"].asText())
        assertEquals("u_fra", s["created_by"].asText())
        assertEquals("u_frm", s["approved_by"].asText())
        assertEquals(body, suspend("mer_004", key).andExpect { status { isCreated() } }.andReturn().response.contentAsString)
        suspend("mer_004").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ALREADY_SUSPENDED") }
        }

        assertTrue(requests.calls.any { it.kind == "cancel" }, "the waiting request is cancelled at the payment request service")
        assertEquals(
            "CANCELLED",
            jdbc.sql("SELECT status FROM merchant_requests WHERE request_id = :r").param("r", rq).query(String::class.java).single(),
        )
        assertEquals(
            listOf("payment.cancelled"),
            jdbc.sql("SELECT event_type FROM webhook_deliveries WHERE payment_id = :p").param("p", pay).query(String::class.java).list(),
        )
        create("mer_004", "term_004_01").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MERCHANT_SUSPENDED") }
        }

        val m = read("/merchants/mer_004")
        assertEquals("SUSPENDED", m["status"].asText())
        assertEquals(s["id"].asText(), m["suspension"]["id"].asText())
        assertEquals("SUSPENDED", read("/merchants?status=SUSPENDED")["items"][0]["status"].asText())

        mvc.post("$BASE/merchants/mer_001/suspensions") {
            asStaff(tenant = "sbkb", checker = "u_frm")
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"x"}"""
        }.andExpect { status { isNotFound() } }
        mvc.post("$BASE/merchants/mer_001/suspensions") {
            asStaff(checker = "u_frm")
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"x","close":true}"""
        }.andExpect { status { isBadRequest() } }

        // ME-03: reinstating lifts the suspension with a different checker and lets payments in again.
        val sid = s["id"].asText()
        reinstate("mer_004", sid, checker = null).andExpect { status { isForbidden() } }
        reinstate("mer_004", sid, checker = "u_fra").andExpect { status { isForbidden() } }
        reinstate("mer_004", "sus_unknown").andExpect { status { isNotFound() } }
        reinstate("mer_004", sid).andExpect { status { isNoContent() } }
        reinstate("mer_004", sid).andExpect { status { isNoContent() } }
        val back = read("/merchants/mer_004")
        assertEquals("ACTIVE", back["status"].asText())
        assertNull(back["suspension"])
        assertEquals("u_fra", back["suspensions"][0]["lifted_by"].asText())
        assertTrue(back["suspensions"][0].has("lifted_at"))
        create("mer_004", "term_004_01").andExpect { status { isCreated() } }
    }

    @Test
    fun `ME-03 a waiting request the cancel could not reach is cancelled by the next sweep`() {
        val (rq, _) = created("mer_004", "term_004_02")
        requests.onCancel = { Answer(503, """{"code":"UNAVAILABLE"}""") }
        val s = mapper.readTree(suspend("mer_004").andExpect { status { isCreated() } }.andReturn().response.contentAsString)
        val status = {
            jdbc.sql("SELECT status FROM merchant_requests WHERE request_id = :r").param("r", rq).query(String::class.java).single()
        }
        assertEquals("CREATED", status(), "the suspension stands even when the payment request service is away")

        requests.onCancel = { Answer(200, """{"status":"CANCELLED"}""") }
        payments.cancelForSuspendedMerchants()
        assertEquals("CANCELLED", status())
        reinstate("mer_004", s["id"].asText()).andExpect { status { isNoContent() } }
    }
}
