package example.facepal.riskengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * The fraud reports (gateway-v1 `getReportData`, ADR-0050), worked out by hand from the alerts of
 * 10 November 2026 (all in ILS):
 *
 * A1 P1 RISK_CRITICAL, declined, 300.00, confirmed fraud after 30 minutes.
 * A2 P2 RISK_HIGH, held, 120.50, confirmed fraud after 6 hours, past its 4-hour service level.
 * A3 P2 RISK_HIGH, held, 80.00, a genuine customer, closed after 90 minutes.
 * A4 P2 WATCHLIST_HIT, approved, 40.00, still open (escalated), long past its service level.
 * A5 P2 WATCHLIST_HIT, approved, 55.00, confirmed fraud two days later: the money went.
 * A6 P2 WATCHLIST_HIT on A1's payment, confirmed fraud after 40 minutes: one payment, counted once.
 * sbka's alert is never in sbkb's reports.
 */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "risk.escalation-interval=1h"])
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FraudReportsTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_fraud_reports_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()

        private fun ts(s: String) = Timestamp.from(Instant.parse("2026-11-${s}Z"))
    }

    private val mapper = ObjectMapper().registerKotlinModule()

    private fun alert(
        priority: String,
        type: String,
        status: String,
        pay: String,
        action: String,
        amount: String,
        created: String,
        closed: String?,
        tenant: String = "sbkb",
    ) {
        val due = Instant.parse("2026-11-${created}Z").plusSeconds(if (priority == "P1") 3600 else 4 * 3600)
        jdbc
            .sql(
                "INSERT INTO fraud_alerts (id, tenant_id, type, priority, status, payment_id, action, amount, currency, created_at, " +
                    "ack_due_at, resolve_due_at, escalated_to, closed_at, updated_at) " +
                    "VALUES (:id, :t, :type, :p, :s, :pay, :a, :amount, 'ILS', :c, :c, :due, :to, :closed, :c)",
            ).param("id", "fa_" + UUID.randomUUID().toString().take(8))
            .param("t", tenant)
            .param("type", type)
            .param("p", priority)
            .param("s", status)
            .param("pay", pay)
            .param("a", action)
            .param("amount", java.math.BigDecimal(amount))
            .param("c", ts(created))
            .param("due", Timestamp.from(due))
            .param("to", if (status == "ESCALATED") "FRM" else null)
            .param("closed", closed?.let { ts(it) })
            .update()
    }

    private fun assessment(pay: String, action: String, vararg reasons: String) = jdbc
        .sql(
            "INSERT INTO risk_assessments (id, payment_id, tenant_id, score, band, action, model_version, rules_version, reasons, " +
                "assessed_at) VALUES (:id, :p, 'sbkb', 70, 'HIGH', :a, 'm1', 'r1', :r, :at)",
        ).param("id", "ra_" + UUID.randomUUID().toString().take(8))
        .param("p", pay)
        .param("a", action)
        .param("r", mapper.writeValueAsString(reasons.map { mapOf("code" to it, "text" to it, "points" to 10) }))
        .param("at", ts("10T09:59:59"))
        .update()

    private fun labelledCheck(result: String, reason: String) = jdbc
        .sql(
            "INSERT INTO face_checks (id, tenant_id, device_id, created_at, result, reason_code, label, labelled_at) " +
                "VALUES (:id, 'sbkb', 'dev_r2', :at, :r, :reason, 'genuine', :at)",
        ).param("id", "fc_" + UUID.randomUUID().toString().take(8))
        .param("at", ts("10T13:00:00"))
        .param("r", result)
        .param("reason", reason)
        .update()

    private fun proposal(rule: String, value: String, status: String, at: String, tenant: String = "sbkb") = jdbc
        .sql(
            "INSERT INTO fraud_rule_proposals (id, tenant_id, rule_id, proposed_value, currency, status, justification, proposed_by, " +
                "approved_by, created_at) VALUES (:id, :t, :rule, :v, :cur, :s, 'free text that never leaves', 'u_fra_1', 'u_frm_1', :at)",
        ).param("id", "rp_$at".replace(":", "").replace("-", ""))
        .param("t", tenant)
        .param("rule", rule)
        .param("v", value)
        .param("cur", if (rule.startsWith("limits")) "ILS" else null)
        .param("s", status)
        .param("at", ts(at))
        .update()

    @BeforeAll
    fun alerts() {
        alert("P1", "RISK_CRITICAL", "CLOSED_FRAUD", "pay_a1", "DECLINE", "300.00", "10T08:00:00", "10T08:30:00")
        alert("P2", "RISK_HIGH", "CLOSED_FRAUD", "pay_a2", "HOLD", "120.50", "10T09:00:00", "10T15:00:00")
        alert("P2", "RISK_HIGH", "CLOSED_GENUINE", "pay_a3", "HOLD", "80.00", "10T10:00:00", "10T11:30:00")
        alert("P2", "WATCHLIST_HIT", "ESCALATED", "pay_a4", "APPROVE", "40.00", "10T11:00:00", null)
        alert("P2", "WATCHLIST_HIT", "CLOSED_FRAUD", "pay_a5", "APPROVE", "55.00", "10T12:00:00", "12T12:00:00")
        alert("P2", "WATCHLIST_HIT", "CLOSED_FRAUD", "pay_a1", "DECLINE", "300.00", "10T08:00:00", "10T08:40:00")
        alert("P1", "RISK_CRITICAL", "CLOSED_FRAUD", "pay_x1", "DECLINE", "999.00", "10T08:00:00", "10T08:10:00", tenant = "sbka")
        assessment("pay_a3", "HOLD", "NEW_DEVICE_HIGH_VALUE", "NIGHT_HIGH_VALUE")
        labelledCheck("failed", "EVIDENCE_MATCH_LOW")
        labelledCheck("blocked", "EVIDENCE_DEVICE_ROOTED")
        proposal("limits.max_payment", "800.00", "APPROVED", "10T14:00:00")
        proposal("bands.high_from", "60", "AWAITING_FACEPAL", "10T15:00:00")
        proposal("limits.max_payment", "1.00", "APPROVED", "10T16:00:00", tenant = "sbka")
    }

    @Suppress("UNCHECKED_CAST")
    private fun report(id: String, query: String = "from=2026-11-10&to=2026-11-10&time_zone=UTC"): Pair<List<String>, List<List<String?>>> {
        val body: Map<String, Any?> = mapper.readValue(
            mvc
                .get("/internal/gateway/v1/reports/$id?$query") { header("X-FacePal-Tenant", "sbkb") }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString,
        )
        return body["columns"] as List<String> to body["rows"] as List<List<String?>>
    }

    @Test
    fun `RP-14 alerts per priority, type, status and age band, with those past their service level`() {
        val (columns, rows) = report("RP-14")
        assertEquals(listOf("priority", "type", "alert_status", "age_band", "alerts", "past_resolution_due"), columns)
        assertEquals(
            listOf(
                listOf("P1", "RISK_CRITICAL", "CLOSED_FRAUD", "under_1h", "1", "0"),
                listOf("P2", "RISK_HIGH", "CLOSED_FRAUD", "4h_to_24h", "1", "1"),
                listOf("P2", "RISK_HIGH", "CLOSED_GENUINE", "1h_to_4h", "1", "0"),
                // A closed alert's age is how long it took; an open one's is its age now.
                listOf("P2", "WATCHLIST_HIT", "CLOSED_FRAUD", "under_1h", "1", "0"),
                listOf("P2", "WATCHLIST_HIT", "CLOSED_FRAUD", "1d_to_3d", "1", "1"),
                listOf("P2", "WATCHLIST_HIT", "ESCALATED", "over_3d", "1", "1"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-16 confirmed fraud value per month and currency, and the part declined or held`() {
        val (columns, rows) = report("RP-16", "from=2026-11-01&to=2026-11-30&time_zone=UTC")
        assertEquals(
            listOf("month", "currency", "confirmed_payments", "confirmed_value", "saved_payments", "value_saved", "value_lost"),
            columns,
        )
        // A1's payment has two confirmed alerts and is counted once; A5 was approved, so its 55.00 was lost.
        assertEquals(listOf(listOf("2026-11", "ILS", "3", "475.50", "2", "420.50", "55.00")), rows)
    }

    @Test
    fun `RP-17 genuine customers stopped, per reason, from alerts closed genuine and face checks labelled genuine`() {
        val (columns, rows) = report("RP-17")
        assertEquals(listOf("source", "reason_code", "stepped_up", "held", "declined"), columns)
        assertEquals(
            listOf(
                listOf("alert", "NEW_DEVICE_HIGH_VALUE", "0", "1", "0"),
                listOf("alert", "NIGHT_HIGH_VALUE", "0", "1", "0"),
                listOf("face_check", "EVIDENCE_DEVICE_ROOTED", "0", "0", "1"),
                listOf("face_check", "EVIDENCE_MATCH_LOW", "0", "0", "1"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-20 every rule change with its maker and checker, never the justification`() {
        val (columns, rows) = report("RP-20")
        assertEquals(
            listOf("proposal_id", "rule_id", "proposed_value", "currency", "proposal_status", "proposed_by", "approved_by", "created_at"),
            columns,
        )
        assertEquals(
            listOf(
                listOf(
                    "rp_10T140000",
                    "limits.max_payment",
                    "800.00",
                    "ILS",
                    "APPROVED",
                    "u_fra_1",
                    "u_frm_1",
                    "2026-11-10T14:00:00Z",
                ),
                listOf(
                    "rp_10T150000",
                    "bands.high_from",
                    "60",
                    null,
                    "AWAITING_FACEPAL",
                    "u_fra_1",
                    "u_frm_1",
                    "2026-11-10T15:00:00Z",
                ),
            ),
            rows,
        )
    }
}
