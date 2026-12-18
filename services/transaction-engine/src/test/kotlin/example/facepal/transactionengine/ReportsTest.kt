package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.Payments
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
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

/**
 * The payment reports (gateway-v1 `getReportData`, ADR-0030): one day of five payments for
 * sbkb, every figure worked out by hand.
 *
 * 08:00 10.10 credited, 0.8 s at the gateway, 3.4 s at iBURAQ.
 * 08:30 0.95 credited, iBURAQ took 12 s (over the 10-second rule).
 * 09:00 5.00 declined by risk at the gateway.
 * 10:00 20.00 rejected by iBURAQ with AC04 (raises EX-03).
 * 23:00 7.00 sent, no answer yet; in Asia/Hebron (UTC+2) that is already 11 March.
 *
 * The first three came through a channel (NFC or QR at a till, online, a push at a till); the
 * last two carry none, like payments handed over before the channel was passed (ADR-0050).
 * On 1 April four more are declined, three of them in the minute 08:15 (RP-02's peak).
 */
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
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
    @Autowired val jdbc: org.springframework.jdbc.core.simple.JdbcClient,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_reports_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    private val day = Instant.parse("2027-03-10T08:00:00Z")
    private lateinit var first: String
    private lateinit var second: String
    private lateinit var declined: String
    private lateinit var open: String

    @BeforeAll
    fun aDayOfPayments() {
        bank.reset()
        first = sent(pay("10.10", day, channel = "pos_nfc_qr"))
        result(first, "CREDITED", Duration.ofMillis(3400))
        second = sent(pay("0.95", day.plusSeconds(1800), channel = "online"))
        result(second, "CREDITED", Duration.ofSeconds(12))
        declined = pay("5.00", day.plusSeconds(3600), decline = true, channel = "pos_push")
        result(sent(pay("20.00", day.plusSeconds(7200))), "REJECTED", Duration.ofSeconds(2), "AC04")
        open = sent(pay("7.00", Instant.parse("2027-03-10T23:00:00Z"), channel = "kiosk"))
        for (at in listOf("08:15:10", "08:15:40", "08:15:59", "08:40:00")) pay("1.00", Instant.parse("2027-04-01T${at}Z"), decline = true)
        clock.now = Instant.parse("2027-03-10T23:30:00Z")
    }

    private fun pay(amount: String, at: Instant, decline: Boolean = false, channel: String? = null): String {
        clock.now = at
        val pay = Ids.new("pay", at)
        val risk =
            if (decline) {
                mapOf(
                    "risk" to
                        mapOf(
                            "score" to 95,
                            "band" to "CRITICAL",
                            "action" to "DECLINE",
                            "model_version" to "m1",
                            "decline_code" to "RISK_CRITICAL",
                        ),
                )
            } else {
                emptyMap()
            }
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
            ) + risk + (if (channel != null) mapOf("channel" to channel) else emptyMap())
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        return pay
    }

    /** 0.8 seconds at the gateway, then the bank accepts and sends it to iBURAQ at once. */
    private fun sent(id: String): String {
        clock.advance(Duration.ofMillis(800))
        payments.drive(id)
        return id
    }

    private fun result(id: String, status: String, after: Duration, reason: String? = null) {
        clock.advance(after)
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "br-$id")
            contentType = MediaType.APPLICATION_JSON
            content =
                mapper.writeValueAsString(
                    mapOf("payment_id" to id, "status" to status, "reason_code" to reason).filterValues {
                        it != null
                    },
                )
        }.andExpect { status { isNoContent() } }
    }

    @Suppress("UNCHECKED_CAST")
    private fun report(id: String, query: String, tenant: String = "sbkb"): Pair<List<String>, List<List<String?>>> {
        val body: Map<String, Any?> = mapper.readValue(
            mvc
                .get("/internal/gateway/v1/reports/$id?$query") { header("X-FacePal-Tenant", tenant) }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString,
        )
        assertEquals(id, body["report_id"])
        assertEquals(clock.instant().toString(), body["generated_at"])
        return body["columns"] as List<String> to body["rows"] as List<List<String?>>
    }

    @Test
    fun `RP-01 counts, success rate and credited value per day, as decimal strings`() {
        val (columns, rows) = report("RP-01", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(
            listOf("date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate", "credited_value"),
            columns,
        )
        assertEquals(listOf(listOf("2027-03-10", "account", "ILS", "5", "2", "2", "1", "0.4000", "11.05")), rows)

        val (_, hebron) = report("RP-01", "from=2027-03-10&to=2027-03-11&time_zone=Asia/Hebron")
        assertEquals(
            listOf(
                listOf("2027-03-10", "account", "ILS", "4", "2", "2", "0", "0.5000", "11.05"),
                listOf("2027-03-11", "account", "ILS", "1", "0", "0", "1", "0.0000", "0.00"),
            ),
            hebron,
            "days are counted in the bank's time zone",
        )
        assertEquals(
            emptyList<Any>(),
            report("RP-01", "from=2027-03-10&to=2027-03-10&time_zone=UTC", tenant = "sbkc").second,
            "only the payer's bank",
        )
        assertEquals(emptyList<Any>(), report("RP-01", "from=2027-03-10&to=2027-03-10&time_zone=UTC&merchant_id=mer_002").second)
    }

    @Test
    fun `RP-03 failures by end state, reason code and the station that stopped them`() {
        val (columns, rows) = report("RP-03", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(listOf("status", "reason_code", "station", "payments", "share_of_all"), columns)
        assertEquals(
            listOf(
                listOf("DECLINED", "RISK_CRITICAL", "gateway", "1", "0.2000"),
                listOf("REJECTED", "AC04", "iburaq", "1", "0.2000"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-04 p50 and p95 per station against the 10-second iBURAQ rule`() {
        val (columns, rows) = report("RP-04", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(listOf("date", "station", "payments", "p50_ms", "p95_ms", "over_10s"), columns)
        assertEquals(
            listOf(
                // The declined payment never reached the bank; the open one has no answer yet.
                listOf("2027-03-10", "gateway", "4", "800", "800", "0"),
                listOf("2027-03-10", "bank", "4", "0", "0", "0"),
                listOf("2027-03-10", "iburaq", "2", "3400", "12000", "1"),
                listOf("2027-03-10", "end_to_end", "2", "4200", "12800", "1"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-05 open exceptions by type and age band, with those past their service level`() {
        val (columns, rows) = report("RP-05", "from=2027-03-10&to=2027-03-10")
        assertEquals(listOf("type", "age_band", "open", "past_due", "oldest_raised_at"), columns)
        // Raised at 10:00:02.8, read at 23:30: 13.5 hours old, past its 4-hour service level.
        assertEquals(listOf(listOf("EX-03", "4h_to_24h", "1", "1", "2027-03-10T10:00:02Z")), rows)
    }

    @Test
    fun `RP-30 incidents, minutes affected and availability per service, cut to the period`() {
        fun incident(service: String, state: String, from: String, to: String?) = jdbc
            .sql(
                "INSERT INTO integration_incidents (id, tenant_id, service, state, started_at, ended_at) VALUES (:id, 'sbkb', :s, :st, :a, :b)",
            )
            .param("id", "inc_" + UUID.randomUUID().toString().take(8))
            .param("s", service)
            .param("st", state)
            .param("a", java.sql.Timestamp.from(Instant.parse(from)))
            .param("b", to?.let { java.sql.Timestamp.from(Instant.parse(it)) })
            .update()
        incident("iburaq", "DOWN", "2027-03-10T10:00:00Z", "2027-03-10T10:30:00Z")
        incident("connector", "DEGRADED", "2027-03-09T23:50:00Z", "2027-03-10T00:10:00Z")
        incident("connector", "DOWN", "2027-03-10T23:00:00Z", null)
        incident("iburaq", "DOWN", "2027-03-08T10:00:00Z", "2027-03-08T11:00:00Z")
        val (columns, rows) = report("RP-30", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(listOf("service", "incidents", "open_now", "minutes_affected", "availability"), columns)
        // The period runs to now (23:30), 84,600 seconds: 2,400 of them affected for the connector, 1,800 for iBURAQ.
        assertEquals(listOf(listOf("connector", "2", "1", "40", "0.9716"), listOf("iburaq", "1", "0", "30", "0.9787")), rows)
    }

    @Test
    fun `RP-02 payments per hour, the busiest minute and its share of the bank's rate limit`() {
        val (columns, rows) = report("RP-02", "from=2027-03-10&to=2027-04-01&time_zone=UTC")
        assertEquals(listOf("date", "hour", "payments", "peak_minute", "peak_minute_payments", "capacity_used"), columns)
        // sbkb may send 50 a second (tenants/sbkb.yaml), 3,000 a minute.
        assertEquals(
            listOf(
                listOf("2027-03-10", "08", "2", "08:00", "1", "0.0003"),
                listOf("2027-03-10", "09", "1", "09:00", "1", "0.0003"),
                listOf("2027-03-10", "10", "1", "10:00", "1", "0.0003"),
                listOf("2027-03-10", "23", "1", "23:00", "1", "0.0003"),
                listOf("2027-04-01", "08", "4", "08:15", "3", "0.0010"),
            ),
            rows,
        )
        val (_, hebron) = report("RP-02", "from=2027-03-11&to=2027-03-11&time_zone=Asia/Hebron")
        assertEquals(listOf(listOf("2027-03-11", "01", "1", "01:00", "1", "0.0003")), hebron, "hours in the bank's time zone")
    }

    @Test
    fun `RP-06 closed exceptions per resolver and type, within and outside the service level`() {
        fun closed(pay: String, type: String, due: String, at: String, by: String?, status: String = "RESOLVED") {
            val id = "ex_" + UUID.randomUUID().toString().take(8)
            jdbc
                .sql(
                    "INSERT INTO exceptions (id, tenant_id, payment_id, type, status, raised_at, due_at, updated_at) " +
                        "VALUES (:id, 'sbkb', :p, :t, :s, :r, :d, :a)",
                ).param("id", id)
                .param("p", pay)
                .param("t", type)
                .param("s", status)
                .param("r", java.sql.Timestamp.from(Instant.parse("2027-03-10T09:00:00Z")))
                .param("d", java.sql.Timestamp.from(Instant.parse(due)))
                .param("a", java.sql.Timestamp.from(Instant.parse(at)))
                .update()
            jdbc
                .sql(
                    "INSERT INTO exception_changes (id, exception_id, seq, at, before_status, after_status, actor_sub) " +
                        "VALUES (:id, :e, 1, :a, 'OPEN', :s, :by)",
                ).param("id", "exc_" + UUID.randomUUID().toString().take(8))
                .param("e", id)
                .param("a", java.sql.Timestamp.from(Instant.parse(at)))
                .param("s", status)
                .param("by", by)
                .update()
        }
        closed(declined, "EX-01", due = "2027-03-10T12:00:00Z", at = "2027-03-10T11:00:00Z", by = "u_ops_1")
        closed(open, "EX-10", due = "2027-03-10T12:00:00Z", at = "2027-03-10T13:00:00Z", by = "u_ops_1", status = "WRITTEN_OFF")
        closed(second, "EX-02", due = "2027-03-10T12:00:00Z", at = "2027-03-10T10:30:00Z", by = null)
        closed(first, "EX-09", due = "2027-03-12T12:00:00Z", at = "2027-03-12T10:30:00Z", by = "u_ops_1")
        val (columns, rows) = report("RP-06", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(
            listOf("resolver", "type", "closed", "resolved", "written_off", "within_service_level", "outside_service_level"),
            columns,
        )
        assertEquals(
            listOf(
                // Closed by FacePal itself: a retry that went through (ADR-0047).
                listOf("facepal", "EX-02", "1", "1", "0", "1", "0"),
                listOf("u_ops_1", "EX-01", "1", "1", "0", "1", "0"),
                listOf("u_ops_1", "EX-10", "1", "0", "1", "0", "1"),
            ),
            rows,
            "the EX-09 closed on 12 March is outside the period",
        )
    }

    @Test
    fun `RP-07 payments and credited value per month, channel and funding source`() {
        val (columns, rows) = report("RP-07", "from=2027-03-01&to=2027-03-31&time_zone=UTC")
        assertEquals(listOf("month", "channel", "funding_source", "currency", "payments", "share_of_month", "credited_value"), columns)
        assertEquals(
            listOf(
                listOf("2027-03", "online", "account", "ILS", "1", "0.2000", "0.95"),
                listOf("2027-03", "pos_nfc_qr", "account", "ILS", "1", "0.2000", "10.10"),
                listOf("2027-03", "pos_push", "account", "ILS", "1", "0.2000", "0.00"),
                // Handed over without a channel, or with one the engine does not know ("kiosk").
                listOf("2027-03", "unknown", "account", "ILS", "2", "0.4000", "0.00"),
            ),
            rows,
        )
        assertEquals(
            listOf("2027-04", "unknown", "account", "ILS", "4", "1.0000", "0.00"),
            report("RP-07", "from=2027-03-01&to=2027-04-30&time_zone=UTC").second.last(),
        )
        fun channel(pay: String): Any? = jdbc
            .sql(
                "SELECT payload FROM outbox WHERE topic = 'facepal.payment.v1' AND aggregate_id = :id " +
                    "AND event_type = 'PAYMENT_SUBMITTED_TO_BANK'",
            )
            .param("id", pay)
            .query(String::class.java)
            .single()
            .let { mapper.readValue<Map<String, Any?>>(it)["channel"] }
        assertEquals("pos_nfc_qr", channel(first), "the payment events carry the channel too")
        assertEquals("online", channel(second))
    }

    @Test
    fun `RP-25 recalls and refunds per kind, status and currency, with what came back`() {
        fun recall(pay: String, status: String) = jdbc
            .sql(
                "INSERT INTO recalls (id, payment_id, tenant_id, reason_code, status, maker_sub, checker_sub, requested_at, updated_at) " +
                    "VALUES (:id, :p, 'sbkb', 'DUPL', :s, 'u_ops_1', 'u_sup_1', :at, :at)",
            ).param("id", "rc_" + UUID.randomUUID().toString().take(8))
            .param("p", pay)
            .param("s", status)
            .param("at", java.sql.Timestamp.from(Instant.parse("2027-03-10T12:00:00Z")))
            .update()
        fun refund(pay: String, amount: String, status: String, checker: String?) = jdbc
            .sql(
                "INSERT INTO refunds (id, payment_id, tenant_id, merchant_tenant_id, amount, currency, status, end_to_end_id, " +
                    "checker_sub, created_at, updated_at) VALUES (:id, :p, 'sbkb', 'sbka', :a, 'ILS', :s, :e2e, :c, :at, :at)",
            ).param("id", "rf_" + UUID.randomUUID().toString().take(8))
            .param("p", pay)
            .param("a", amount)
            .param("s", status)
            .param("e2e", "E2ERP25" + UUID.randomUUID().toString().replace("-", "").take(20))
            .param("c", checker)
            .param("at", java.sql.Timestamp.from(Instant.parse("2027-03-10T12:00:00Z")))
            .update()
        recall(first, "ACCEPTED")
        recall(second, "REJECTED")
        refund(first, "2.00", "COMPLETED", checker = "u_sup_1")
        refund(second, "0.50", "PENDING", checker = null)
        val (columns, rows) = report("RP-25", "from=2027-03-10&to=2027-03-10&time_zone=UTC")
        assertEquals(
            listOf("request_type", "request_status", "currency", "requests", "approved_by_checker", "amount_requested", "amount_returned"),
            columns,
        )
        assertEquals(
            listOf(
                // A recall asks for the whole payment back; only an accepted one returns it.
                listOf("recall", "ACCEPTED", "ILS", "1", "1", "10.10", "10.10"),
                listOf("recall", "REJECTED", "ILS", "1", "1", "0.95", "0.00"),
                listOf("refund", "COMPLETED", "ILS", "1", "1", "2.00", "2.00"),
                // A merchant's own refund through the merchant API has no checker.
                listOf("refund", "PENDING", "ILS", "1", "0", "0.50", "0.00"),
            ),
            rows,
        )
        assertEquals(emptyList<Any>(), report("RP-25", "from=2027-03-10&to=2027-03-10&time_zone=UTC", tenant = "sbkc").second)
    }

    @Test
    fun `RP-F1 a bad period, time zone, merchant or report is refused`() {
        for (q in listOf("from=2027-03-10", "from=2027-03-10&to=2027-03-09", "from=2026-01-01&to=2027-03-10", "from=x&to=y")) {
            mvc.get("/internal/gateway/v1/reports/RP-01?$q") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isBadRequest() } }
        }
        mvc.get("/internal/gateway/v1/reports/RP-01?from=2027-03-10&to=2027-03-10&time_zone=Mars/Base") {
            header("X-FacePal-Tenant", "sbkb")
        }.andExpect { status { isBadRequest() } }
        mvc.get("/internal/gateway/v1/reports/RP-01?from=2027-03-10&to=2027-03-10&merchant_id=x' OR 1=1") {
            header("X-FacePal-Tenant", "sbkb")
        }.andExpect { status { isBadRequest() } }
        mvc.get("/internal/gateway/v1/reports/RP-26?from=2027-03-10&to=2027-03-10") {
            header("X-FacePal-Tenant", "sbkb")
        }.andExpect { status { isNotFound() } }
    }
}
