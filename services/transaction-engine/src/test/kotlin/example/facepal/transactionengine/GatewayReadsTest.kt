package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.Payments
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The dashboard's reads (gateway-v1 through gateway-api, ADR-0027): search, detail, journey, stats. */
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
class GatewayReadsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_reads_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    private val ref = "acct_tok_secret_" + UUID.randomUUID().toString().take(6)

    private fun pay(amount: String, at: Instant, risk: String? = null, holdFor: Duration? = null, device: String? = null): String {
        clock.now = at
        val pay = example.facepal.common.Ids.new("pay", at)
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to example.facepal.common.Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to ref,
                "step_up_confirmed" to false,
            ) + (device?.let { mapOf("device_id" to it) } ?: emptyMap()) + (
                risk?.let {
                    mapOf(
                        "risk" to
                            mapOf(
                                "score" to if (holdFor != null) 72 else 95,
                                "band" to if (holdFor != null) "HIGH" else "CRITICAL",
                                "action" to it,
                                "model_version" to "m1",
                            ) + (
                                holdFor?.let { d -> mapOf("hold_until" to at.plus(d).toString()) }
                                    ?: mapOf("decline_code" to "RISK_CRITICAL")
                                ),
                    )
                } ?: emptyMap()
                )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        return pay
    }

    private fun credit(id: String) {
        bank.reset()
        clock.advance(Duration.ofMillis(800))
        payments.drive(id) // AUTHORISED -> SUBMITTED -> SENT
        clock.advance(Duration.ofMillis(3400))
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "br-$id")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to id, "status" to "CREDITED"))
        }.andExpect { status { isNoContent() } }
    }

    private fun read(path: String, tenant: String = "sbkb"): Map<String, Any?> = mapper.readValue(
        mvc
            .get(path) { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isOk() } }
            .andReturn()
            .response.contentAsString,
    )

    @Suppress("UNCHECKED_CAST")
    private fun items(page: Map<String, Any?>) = page["items"] as List<Map<String, Any?>>

    @Test
    fun `CU-05 a customer's payments are their devices' payments`() {
        val day = Instant.parse("2027-01-12T08:00:00Z")
        val phone = "dev_01JF8Q2K9D4X7M5N3P2R6S8C01"
        val tablet = "dev_01JF8Q2K9D4X7M5N3P2R6S8C02"
        val a = pay("10.00", day, device = phone)
        val b = pay("20.00", day.plusSeconds(60), device = tablet)
        pay("30.00", day.plusSeconds(120), device = "dev_01JF8Q2K9D4X7M5N3P2R6S8C03")
        assertEquals(listOf(a), items(read("/internal/gateway/v1/payments?device_id=$phone")).map { it["id"] })
        assertEquals(listOf(b, a), items(read("/internal/gateway/v1/payments?device_id=$phone&device_id=$tablet")).map { it["id"] })
        assertEquals(listOf(b, a), items(read("/internal/gateway/v1/payments?device_id=$phone,$tablet")).map { it["id"] })
        assertEquals(
            emptyList<Any>(),
            items(read("/internal/gateway/v1/payments?device_id=$phone", tenant = "sbka")),
            "the payer's bank only",
        )
        val many = (1..21).joinToString("&") { "device_id=dev_$it" }
        mvc.get("/internal/gateway/v1/payments?$many") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isBadRequest() } }
    }

    @Test
    fun `TX-01 search by a single key, by filters, and in pages, only for the payer's bank`() {
        val day = Instant.parse("2027-01-11T08:00:00Z")
        val a = pay("10.00", day)
        val b = pay("250.00", day.plusSeconds(60))
        val c = pay("99.99", day.plusSeconds(120))
        credit(b)
        val window = "from=2027-01-11T07:00:00Z&to=2027-01-11T09:00:00Z"

        assertEquals(listOf(c, b, a), items(read("/internal/gateway/v1/payments?$window")).map { it["id"] }, "newest first")
        assertEquals(listOf(b), items(read("/internal/gateway/v1/payments?q=$b")).map { it["id"] })
        val e2e = items(read("/internal/gateway/v1/payments?q=$b")).single()["end_to_end_id"] as String
        assertEquals(listOf(b), items(read("/internal/gateway/v1/payments?q=$e2e")).map { it["id"] })
        assertEquals(emptyList<Any>(), items(read("/internal/gateway/v1/payments?q=${b.dropLast(3)}")), "exact match only")
        assertEquals(listOf(b), items(read("/internal/gateway/v1/payments?$window&status=CREDITED,FINAL")).map { it["id"] })
        assertEquals(
            listOf(c, b),
            items(read("/internal/gateway/v1/payments?$window&amount_min=50.00&amount_max=250.00")).map { it["id"] },
            "amounts compare as decimals, not strings",
        )
        val first = read("/internal/gateway/v1/payments?$window&limit=2")
        assertEquals(listOf(c, b), items(first).map { it["id"] })
        val second = read("/internal/gateway/v1/payments?$window&limit=2&cursor=${first["next_cursor"]}")
        assertEquals(listOf(a), items(second).map { it["id"] })
        assertNull(second["next_cursor"])

        assertEquals(emptyList<Any>(), items(read("/internal/gateway/v1/payments?$window", tenant = "sbka")), "the merchant's bank")
        mvc.get("/internal/gateway/v1/payments/$b") { header("X-FacePal-Tenant", "sbkc") }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("PAYMENT_NOT_FOUND") }
        }
        for (bad in listOf("amount_min=1.5", "status=PAID", "limit=501", "from=yesterday", "cursor=%25%25")) {
            mvc.get("/internal/gateway/v1/payments?$bad") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isBadRequest() } }
        }
        val raw = mvc.get("/internal/gateway/v1/payments?$window") {
            header("X-FacePal-Tenant", "sbkb")
        }.andReturn().response.contentAsString
        assertFalse(raw.contains(ref), "never the account reference")
    }

    @Test
    fun `TX-03 detail names the station and the funding source`() {
        val id = pay("87.50", Instant.parse("2027-01-12T08:00:00Z"))
        credit(id)
        val d = read("/internal/gateway/v1/payments/$id")
        assertEquals("CREDITED", d["status"])
        assertEquals("settled", d["station"])
        assertEquals("account", d["funding_source_type"])
        assertEquals("87.50", d["amount"])
        assertEquals("term_001_01", d["terminal_id"])
    }

    @Test
    fun `AN-02 AN-03 the journey replays the recorded timestamps, station by station`() {
        val start = Instant.parse("2027-01-13T08:00:00Z")
        val id = pay("87.50", start)
        credit(id)
        val events = items(read("/internal/gateway/v1/payments/$id/journey"))
        assertEquals(
            listOf(
                "approval.signed" to "gateway",
                "risk.scored" to "gateway",
                "payment.submitted_to_bank" to "bank",
                "bank.accepted" to "bank",
                "iburaq.sent" to "iburaq",
                "iburaq.accepted" to "merchant",
                "merchant.credited" to "settled",
            ),
            events.map { it["type"] to it["station"] },
        )
        val times = events.map { Instant.parse(it["occurred_at"] as String) }
        assertEquals(start, times.first())
        assertEquals(Duration.ofMillis(4200), Duration.between(times.first(), times.last()), "a 4.2-second payment")
        val durations = events.map { (it["duration_ms"] as Number).toLong() }
        assertEquals(0L, durations.first())
        assertEquals(4200L, durations.sum(), "the badges add up to the whole journey")
        assertEquals(events.map { it["id"] }.distinct().size, events.size)

        val page = read("/internal/gateway/v1/payments/$id/journey?limit=3")
        assertEquals(3, items(page).size)
        assertEquals(events.drop(3), items(read("/internal/gateway/v1/payments/$id/journey?cursor=${page["next_cursor"]}")))
    }

    @Test
    fun `a payment blocked by risk stops at the gateway`() {
        val id = pay("87.50", Instant.parse("2027-01-14T08:00:00Z"), risk = "DECLINE")
        val events = items(read("/internal/gateway/v1/payments/$id/journey"))
        assertEquals(listOf("approval.signed", "payment.declined"), events.map { it["type"] })
        assertTrue(events.all { it["station"] == "gateway" })
        assertEquals("DECLINED", events.last()["status"])
        assertEquals("gateway", read("/internal/gateway/v1/payments/$id")["station"])
    }

    @Test
    fun `OV-01 OV-02 stats for a custom period give totals, decimal value and empty buckets`() {
        val t = Instant.parse("2027-01-15T08:00:00Z")
        credit(pay("10.10", t))
        credit(pay("0.95", t.plusSeconds(1800)))
        pay("5.00", t.plusSeconds(3600), risk = "DECLINE")
        val s = read("/internal/gateway/v1/stats?period=custom&from=2027-01-15T07:00:00Z&to=2027-01-15T11:00:00Z")
        assertEquals("custom", s["period"])
        @Suppress("UNCHECKED_CAST")
        val totals = s["totals"] as Map<String, Any?>
        assertEquals(3, totals["count"])
        assertEquals(2, totals["approved"])
        assertEquals(1, totals["declined"])
        assertEquals("11.05", totals["value"], "approved value, summed as decimals")
        assertEquals("ILS", totals["currency"])
        @Suppress("UNCHECKED_CAST")
        val series = s["series"] as List<Map<String, Any?>>
        assertEquals(
            listOf("2027-01-15T07:00:00Z", "2027-01-15T08:00:00Z", "2027-01-15T09:00:00Z", "2027-01-15T10:00:00Z"),
            series.map {
                it["bucket"]
            },
        )
        assertEquals(listOf(0, 2, 1, 0), series.map { it["count"] })
        assertEquals(listOf("0.00", "11.05", "0.00", "0.00"), series.map { it["value"] })

        clock.now = Instant.parse("2027-01-15T08:30:30Z")
        val quarter = read("/internal/gateway/v1/stats?period=15m")
        // 08:15:30 to 08:30:30: the partial first minute and the current minute are both shown.
        assertEquals(16, (quarter["series"] as List<*>).size, "minute buckets up to an hour")
        mvc.get("/internal/gateway/v1/stats?period=custom") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isBadRequest() } }
        mvc.get("/internal/gateway/v1/stats?time_zone=Mars/Base") {
            header("X-FacePal-Tenant", "sbkb")
        }.andExpect { status { isBadRequest() } }
    }

    private fun decide(id: String, decision: String, actor: Boolean = true, key: String? = "hd-$id-$decision") =
        mvc.post("/internal/gateway/v1/fraud/holds/$id/decision") {
            header("X-FacePal-Tenant", "sbkb")
            if (actor) {
                header("X-FacePal-Actor-Sub", "fra_1")
                header("X-FacePal-Actor-Role", "FRA")
                header("X-FacePal-Actor-Base", "FRA")
            }
            key?.let { header("Idempotency-Key", it) }
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("decision" to decision, "note" to "called the customer"))
        }

    @Test
    fun `FD-03 held payments are listed ending soonest first, and a decision releases or declines once`() {
        val day = Instant.parse("2027-01-12T08:00:00Z")
        val late = pay("2500.00", day, risk = "HOLD", holdFor = Duration.ofMinutes(14))
        val soon = pay("1800.00", day.plusSeconds(60), risk = "HOLD", holdFor = Duration.ofMinutes(5))
        pay("10.00", day.plusSeconds(90))
        clock.now = day.plusSeconds(120)

        val first = read("/internal/gateway/v1/fraud/holds?limit=1")
        assertEquals(listOf(soon), items(first).map { it["payment_id"] })
        val row = items(first).single()
        assertEquals("1800.00", row["amount"])
        assertEquals("ILS", row["currency"])
        assertEquals("HIGH", row["risk_band"])
        assertEquals(day.plusSeconds(60).plus(Duration.ofMinutes(5)).toString(), row["hold_until"])
        assertFalse(row.containsKey("source_account_ref"), "never the account reference")
        val next = read("/internal/gateway/v1/fraud/holds?limit=1&cursor=${first["next_cursor"]}")
        assertEquals(listOf(late), items(next).map { it["payment_id"] })
        assertEquals(emptyList<Any>(), items(read("/internal/gateway/v1/fraud/holds", tenant = "sbkc")), "only the payer's bank")

        decide(soon, "release", actor = false).andExpect { status { isForbidden() } }
        decide(soon, "release", key = null).andExpect { status { isBadRequest() } }
        mvc.post("/internal/gateway/v1/fraud/holds/$soon/decision") {
            header("X-FacePal-Tenant", "sbkb")
            header("X-FacePal-Actor-Sub", "fra_1")
            header("X-FacePal-Actor-Base", "FRA")
            header("Idempotency-Key", "hd-extra")
            contentType = MediaType.APPLICATION_JSON
            content = """{"decision":"release","image":"x"}"""
        }.andExpect { status { isBadRequest() } }

        val released = decide(soon, "release").andExpect { status { isOk() } }.andReturn().response.contentAsString
        assertEquals(released, decide(soon, "release").andExpect { status { isOk() } }.andReturn().response.contentAsString)
        assertTrue(mapper.readTree(released)["status"].asText() != "HELD")
        assertFalse(released.contains(ref), "never the account reference")
        decide(soon, "decline").andExpect { status { isConflict() } }
        decide(late, "decline").andExpect { status { isOk() } }
        assertEquals(emptyList<Any>(), items(read("/internal/gateway/v1/fraud/holds")))
    }
}
