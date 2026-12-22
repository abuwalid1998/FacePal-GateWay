package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import example.facepal.riskengine.api.Alerts
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.UUID

/** The Fraud centre's alert queue, risk panel and statistics (ADR-0041), named by BRD FD IDs. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "risk.escalation-interval=1h"])
@AutoConfigureMockMvc
class FraudAlertsTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient, @Autowired val alerts: Alerts) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_fraud_alerts_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()

        const val GW = "/internal/gateway/v1"
    }

    private val mapper = ObjectMapper()

    @BeforeEach
    fun reset() {
        live.probability = 0.05
        jdbc.sql("DELETE FROM fraud_alerts").update()
    }

    private fun assess(probability: Double, amount: String = "40.00", tenant: String = "sbka", merchant: String = "M-12345"): String {
        live.probability = probability
        val pay = "pay_" + Ids.ulid()
        mvc.post("/internal/v1/risk/assessments") {
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment_id":"$pay","tenant_id":"$tenant","merchant_id":"$merchant","amount":"$amount","currency":"ILS",
                "channel":"pos_nfc_qr","fpid":"fp_a${UUID.randomUUID().toString().take(8)}",
                "device_id":"dev_a${UUID.randomUUID().toString().replace("-", "").take(20)}","step_up":false,
                "face_check":{"match_score":0.96,"deepfake_score":0.01}}"""
        }.andExpect { status { isCreated() } }
        Thread.sleep(3)
        return pay
    }

    private fun read(path: String, tenant: String = "sbka", status: Int = 200): JsonNode = mapper.readTree(
        mvc.get(java.net.URI.create(path)) { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    private fun queue(query: String = ""): List<JsonNode> = read("$GW/fraud/alerts$query")["items"].toList()

    private fun update(
        id: String,
        body: String,
        status: Int = 200,
        actor: String? = "u_fra_1",
        key: String = UUID.randomUUID().toString(),
    ) = mapper.readTree(
        mvc.patch("$GW/fraud/alerts/$id") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", key)
            actor?.let { header("X-FacePal-Actor-Sub", it) }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    @Test
    fun `BR-13 with the bank's calendar a P2 counts working time and a P1 does not`() {
        // Work is one minute a day, two hours ago: whatever the time of day, the bank is closed now.
        val now = Instant.now()
        val opens = now.minus(Duration.ofHours(2)).atZone(ZoneOffset.UTC).toLocalTime().withSecond(0).withNano(0)
            .let { if (it == LocalTime.of(23, 59)) LocalTime.of(23, 58) else it }
        val days = DayOfWeek.entries.joinToString(",") { "\"${it.name.take(3)}\"" }
        mvc.put("$GW/calendars/fraud") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", "u_adm1")
            header("X-FacePal-Checker-Sub", "u_adm2")
            contentType = MediaType.APPLICATION_JSON
            content = """{"approved_at":"$now","time_zone":"UTC","business_days":[$days],"holidays":[],
                "work_start":"$opens","work_end":"${opens.plusMinutes(1)}"}"""
        }.andExpect { status { isOk() } }
        try {
            val high = assess(0.8)
            val critical = assess(0.95)
            val q = queue().associateBy { it["payment_id"].asText() }
            fun wait(pay: String) = Duration.between(
                Instant.parse(q.getValue(pay)["created_at"].asText()),
                Instant.parse(q.getValue(pay)["ack_due_at"].asText()),
            )
            assertEquals(Duration.ofMinutes(5), wait(critical))
            assertTrue(wait(high) in Duration.ofDays(14)..Duration.ofDays(15), "15 working minutes are 15 working days here: ${wait(high)}")
        } finally {
            jdbc.sql("DELETE FROM bank_calendars").update()
        }
    }

    @Test
    fun `FD-01 High and Critical payments raise alerts, P1 first then oldest, with service level times`() {
        val high = assess(0.8, amount = "250.00")
        val critical = assess(0.95)
        assess(0.05) // Low: no alert
        val q = queue()
        assertEquals(listOf(critical, high), q.map { it["payment_id"].asText() })
        val p1 = q[0]
        assertEquals(listOf("RISK_CRITICAL", "P1", "NEW", "CRITICAL"), listOf("type", "priority", "status", "band").map { p1[it].asText() })
        val raised = Instant.parse(p1["created_at"].asText())
        assertEquals(raised.plus(Duration.ofMinutes(5)), Instant.parse(p1["ack_due_at"].asText()))
        assertEquals(raised.plus(Duration.ofHours(1)), Instant.parse(p1["resolve_due_at"].asText()))
        val p2 = q[1]
        assertEquals("250.00", p2["amount"].asText())
        assertEquals("ILS", p2["currency"].asText())
        assertTrue(Instant.parse(p2["created_at"].asText()).isBefore(raised), "the P1 comes first although it is newer")
        assertEquals(
            Instant.parse(p2["created_at"].asText()).plus(Duration.ofMinutes(15)),
            Instant.parse(p2["ack_due_at"].asText()),
        )
        assertTrue(p1["fpid"] == null, "the FPID stays in the risk engine")
        // The event names the same alert the queue shows.
        val event = mapper.readTree(
            jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :p AND event_type = 'FRAUD_ALERT_RAISED'").param("p", critical)
                .query(String::class.java).single(),
        )
        assertEquals(p1["id"].asText(), event["alert_id"].asText())
        assertEquals("RISK_CRITICAL", event["alert_type"].asText())
        // Filters, and another bank sees nothing.
        assertEquals(listOf(high), queue("?priority=P2").map { it["payment_id"].asText() })
        assertEquals(listOf(critical), queue("?type=RISK_CRITICAL").map { it["payment_id"].asText() })
        assertEquals(2, queue("?assignee=none").size)
        assertEquals(0, read("$GW/fraud/alerts", tenant = "sbkb")["items"].size())
        read("$GW/fraud/alerts?status=WHATEVER", status = 400)
    }

    @Test
    fun `ME-02 a merchant's detail lists the bank's alerts on that merchant's payments only`() {
        val mine = assess(0.95, merchant = "mer_me02")
        assess(0.95, merchant = "mer_other")
        assertEquals(listOf(mine), queue("?merchant_id=mer_me02").map { it["payment_id"].asText() })
        assertEquals(0, read("$GW/fraud/alerts?merchant_id=mer_me02", tenant = "sbkb")["items"].size())
        read("$GW/fraud/alerts?merchant_id=mer%20me02", status = 400)
    }

    @Test
    fun `FD-01 taking an alert acknowledges it, closing needs an outcome, a closed alert takes no change`() {
        assess(0.95)
        val id = queue().single()["id"].asText()
        val taken = update(id, """{"status":"IN_REVIEW"}""")
        assertEquals("IN_REVIEW", taken["status"].asText())
        assertEquals("u_fra_1", taken["assignee"].asText())
        assertTrue(taken.has("acknowledged_at"))
        assertEquals(1, queue("?assignee=u_fra_1").size)

        update(id, """{"status":"CLOSED"}""", status = 400).also { assertEquals("ALERT_OUTCOME_REQUIRED", it["code"].asText()) }
        update(id, """{"status":"IN_REVIEW","tenant_id":"sbkb"}""", status = 400)
        update(id, """{"status":"IN_REVIEW"}""", status = 403, actor = null)
        update("fa_${Ids.ulid()}", """{"status":"IN_REVIEW"}""", status = 404)

        val key = UUID.randomUUID().toString()
        val closed = update(id, """{"status":"CLOSED_FRAUD","note":"customer confirmed the phone was stolen"}""", key = key)
        assertEquals("CLOSED_FRAUD", closed["status"].asText())
        assertTrue(closed.has("closed_at"))
        // The same key answers the same; another change is refused.
        assertEquals(closed, update(id, """{"status":"CLOSED_FRAUD","note":"customer confirmed the phone was stolen"}""", key = key))
        update(id, """{"status":"IN_REVIEW"}""", status = 409).also { assertEquals("ALERT_CLOSED", it["code"].asText()) }
        assertEquals(0, queue().size)
        assertEquals(1, queue("?status=CLOSED_FRAUD").size)
        // The note stays here: never in the event.
        val payloads = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FRAUD_ALERT_UPDATED'").query(String::class.java).list()
        assertTrue(payloads.isNotEmpty())
        assertFalse(payloads.any { "stolen" in it })
    }

    @Test
    fun `FD-01 an untaken P1 escalates to the fraud manager after 5 minutes, then the head of risk after an hour`() {
        assess(0.95)
        assess(0.8)
        val (p1, p2) = queue().map { it["id"].asText() }
        val raised = Instant.parse(queue()[0]["created_at"].asText())
        assertEquals(0, alerts.escalate(raised.plus(Duration.ofMinutes(4))))
        assertEquals(1, alerts.escalate(raised.plus(Duration.ofMinutes(6))))
        val esc = queue().first { it["id"].asText() == p1 }
        assertEquals("ESCALATED", esc["status"].asText())
        assertEquals("FRM", esc["escalated_to"].asText())
        assertEquals("NEW", queue().first { it["id"].asText() == p2 }["status"].asText(), "a P2 waits for its own times")
        // Past the hour: the P1 goes up again.
        alerts.escalate(raised.plus(Duration.ofMinutes(61)))
        assertEquals("HEAD_OF_RISK", queue().first { it["id"].asText() == p1 }["escalated_to"].asText())
        // Past four hours the P2 is late too; running again changes nothing more.
        assertEquals(1, alerts.escalate(raised.plus(Duration.ofHours(5))))
        assertEquals(0, alerts.escalate(raised.plus(Duration.ofHours(6))))
        val escalations = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FRAUD_ALERT_ESCALATED'").query(String::class.java)
            .list().map { mapper.readTree(it) }.filter { it["alert_id"].asText() in setOf(p1, p2) }
        assertEquals(listOf("FRM", "HEAD_OF_RISK", "FRM"), escalations.map { it["escalated_to"].asText() })
    }

    @Test
    fun `FD-02 the risk panel shows score, band, model version and the top reasons, for the payer's bank only`() {
        val pay = assess(0.95)
        val r = read("$GW/payments/$pay/risk")
        assertEquals("CRITICAL", r["band"].asText())
        assertTrue(r["score"].asInt() >= 90)
        assertTrue(r["model_version"].asText().isNotBlank())
        assertTrue(r["reasons"].size() <= 5)
        assertEquals(r["reasons"].size(), r["reason_details"].size())
        r["reason_details"].forEachIndexed { i, d ->
            assertEquals("${d["text"].asText()}: +${d["points"].asInt()}", r["reasons"][i].asText())
        }
        assertEquals("DECLINE", r["action"].asText())
        read("$GW/payments/$pay/risk", tenant = "sbkb", status = 404)
        read("$GW/payments/not-a-payment/risk", status = 404)
    }

    @Test
    fun `FD-09 statistics count alerts by type, true and false positives, value saved and the time to close`() {
        assess(0.95, amount = "120.00")
        assess(0.95, amount = "30.50")
        assess(0.8, amount = "999.00")
        val ids = queue().map { it["id"].asText() }
        update(ids[0], """{"status":"CLOSED_FRAUD"}""")
        update(ids[1], """{"status":"CLOSED_FRAUD"}""")
        update(ids[2], """{"status":"CLOSED_GENUINE"}""")
        val s = read("$GW/fraud/stats")
        assertEquals(3, s["total"].asInt())
        assertEquals(2, s["by_type"]["RISK_CRITICAL"].asInt())
        assertEquals(1, s["by_priority"]["P2"].asInt())
        assertEquals(2, s["closed_fraud"].asInt())
        assertEquals(1, s["closed_genuine"].asInt())
        assertEquals(0, s["open"].asInt())
        assertEquals("ILS", s["value_saved"][0]["currency"].asText())
        assertEquals("150.50", s["value_saved"][0]["amount"].asText())
        assertEquals(0, s["median_minutes_to_close"].asInt())
        assertNull(read("$GW/fraud/stats", tenant = "sbkb")["median_minutes_to_close"]?.takeUnless { it.isNull }, "nothing closed")
        read("$GW/fraud/stats?from=2026-01-02T00:00:00Z&to=2026-01-01T00:00:00Z", status = 400)
    }

    @Test
    fun `FD-09 value saved counts a payment once however many confirmed alerts it has, as RP-16 does`() {
        val pay = assess(0.95, amount = "70.25")
        val first = queue().single()["id"].asText()
        jdbc.sql(
            """
            INSERT INTO fraud_alerts (id, tenant_id, type, priority, status, payment_id, action, amount, currency, created_at,
              ack_due_at, resolve_due_at, updated_at)
            SELECT 'fa_second', tenant_id, 'WATCHLIST_HIT', 'P2', 'NEW', payment_id, action, amount, currency, created_at,
              ack_due_at, resolve_due_at, updated_at FROM fraud_alerts WHERE payment_id = :p
            """.trimIndent(),
        ).param("p", pay).update()
        update(first, """{"status":"CLOSED_FRAUD"}""")
        jdbc.sql("UPDATE fraud_alerts SET status = 'CLOSED_FRAUD', closed_at = now() WHERE id = 'fa_second'").update()
        val s = read("$GW/fraud/stats")
        assertEquals(2, s["closed_fraud"].asInt(), "alerts are counted each")
        assertEquals("70.25", s["value_saved"].single()["amount"].asText(), "the payment once")
    }
}
