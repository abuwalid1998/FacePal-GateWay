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
 * The face reports (gateway-v1 `getReportData`, ADR-0050), every figure worked out by hand from
 * six face checks of sbkb and one of sbka:
 *
 * 10 March 08:00 passed, Pixel 9, Android 15, SDK 1.0.0; match 0.96, liveness 0.98, deepfake 0.01.
 * 10 March 09:00 passed, Pixel 9; 0.91, 0.95, 0.02.
 * 10 March 10:00 step-up, iPhone 15, iOS 18.1, SDK 1.0.0; 0.72, 0.90, 0.05.
 * 10 March 11:00 failed at deepfake, FF-04, Pixel 9; 0.88, 0.93, 0.95.
 * 10 March 23:30 blocked at capture, FF-02, Galaxy S22, Android 14, SDK 0.9.0; no scores.
 * 11 March 08:00 failed at match, iPhone 15; 0.40, 0.97, 0.03.
 * sbka's check on 10 March is never in sbkb's reports. Three assessments in March score 5, 12, 100.
 */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReportsTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_reports_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()
    }

    private val mapper = ObjectMapper().registerKotlinModule()

    private fun check(
        at: String,
        result: String,
        model: String,
        os: String,
        sdk: String,
        scores: Triple<Double, Double, Double>?,
        step: String? = null,
        ff: String? = null,
        tenant: String = "sbkb",
    ) = jdbc
        .sql(
            "INSERT INTO face_checks (id, tenant_id, device_id, created_at, result, failed_step, fraud_type, match_score, " +
                "liveness_score, deepfake_score, rppg_score, sdk_version, device_model, os_version) " +
                "VALUES (:id, :t, 'dev_r1', :at, :r, :step, :ff, :m, :l, :d, 0.5, :sdk, :model, :os)",
        ).param("id", "fc_" + UUID.randomUUID().toString().take(8))
        .param("t", tenant)
        .param("at", Timestamp.from(Instant.parse(at)))
        .param("r", result)
        .param("step", step)
        .param("ff", ff)
        .param("m", scores?.first, java.sql.Types.DOUBLE)
        .param("l", scores?.second, java.sql.Types.DOUBLE)
        .param("d", scores?.third, java.sql.Types.DOUBLE)
        .param("sdk", sdk)
        .param("model", model)
        .param("os", os)
        .update()

    private fun assessment(at: String, score: Int) = jdbc
        .sql(
            "INSERT INTO risk_assessments (id, payment_id, tenant_id, score, band, action, model_version, rules_version, reasons, " +
                "assessed_at) VALUES (:id, :p, 'sbkb', :s, 'LOW', 'APPROVE', 'm1', 'r1', '[]', :at)",
        ).param("id", "ra_" + UUID.randomUUID().toString().take(8))
        .param("p", "pay_" + UUID.randomUUID().toString().take(8))
        .param("s", score)
        .param("at", Timestamp.from(Instant.parse(at)))
        .update()

    @BeforeAll
    fun checks() {
        check("2027-03-10T08:00:00Z", "passed", "Pixel 9", "15", "1.0.0", Triple(0.96, 0.98, 0.01))
        check("2027-03-10T09:00:00Z", "passed", "Pixel 9", "15", "1.0.0", Triple(0.91, 0.95, 0.02))
        check("2027-03-10T10:00:00Z", "step_up", "iPhone 15", "18.1", "1.0.0", Triple(0.72, 0.90, 0.05))
        check("2027-03-10T11:00:00Z", "failed", "Pixel 9", "15", "1.0.0", Triple(0.88, 0.93, 0.95), step = "deepfake", ff = "FF-04")
        check("2027-03-10T23:30:00Z", "blocked", "Galaxy S22", "14", "0.9.0", null, step = "capture", ff = "FF-02")
        check("2027-03-11T08:00:00Z", "failed", "iPhone 15", "18.1", "1.0.0", Triple(0.40, 0.97, 0.03), step = "match")
        val low = Triple(0.1, 0.1, 0.9)
        check("2027-03-10T12:00:00Z", "failed", "Pixel 9", "15", "1.0.0", low, step = "match", ff = "FF-04", tenant = "sbka")
        assessment("2027-03-10T08:00:01Z", 5)
        assessment("2027-03-10T09:00:01Z", 12)
        assessment("2027-03-20T09:00:01Z", 100)
        assessment("2027-04-01T09:00:01Z", 50)
    }

    @Suppress("UNCHECKED_CAST")
    private fun report(id: String, query: String): Pair<List<String>, List<List<String?>>> {
        val body: Map<String, Any?> = mapper.readValue(
            mvc
                .get("/internal/gateway/v1/reports/$id?$query") { header("X-FacePal-Tenant", "sbkb") }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString,
        )
        assertEquals(id, body["report_id"])
        return body["columns"] as List<String> to body["rows"] as List<List<String?>>
    }

    @Test
    fun `RP-09 checks per day with their pass, step-up and failure rates, and failures by step`() {
        val (columns, rows) = report("RP-09", "from=2027-03-10&to=2027-03-11&time_zone=UTC")
        assertEquals(
            listOf("date", "checks", "passed", "step_up", "failed", "blocked", "pass_rate", "step_up_rate", "fail_rate") +
                listOf("failed_capture", "failed_geometry", "failed_rppg", "failed_deepfake", "failed_match", "failed_signing"),
            columns,
        )
        assertEquals(
            listOf(
                // A blocked check counts as a failure in the rate (ADR-0050): 2 of 5.
                listOf("2027-03-10", "5", "2", "1", "1", "1", "0.4000", "0.2000", "0.4000", "1", "0", "0", "1", "0", "0"),
                listOf("2027-03-11", "1", "0", "0", "1", "0", "0.0000", "0.0000", "1.0000", "0", "0", "0", "0", "1", "0"),
            ),
            rows,
        )
        val (_, hebron) = report("RP-09", "from=2027-03-11&to=2027-03-11&time_zone=Asia/Hebron")
        assertEquals("2", hebron.single()[1], "23:30 UTC is already 11 March in Hebron")
    }

    @Test
    fun `RP-10 face fraud attempts per day, FF type and device model`() {
        val (columns, rows) = report("RP-10", "from=2027-03-10&to=2027-03-11&time_zone=UTC")
        assertEquals(listOf("date", "fraud_type", "device_model", "attempts"), columns)
        assertEquals(listOf(listOf("2027-03-10", "FF-02", "Galaxy S22", "1"), listOf("2027-03-10", "FF-04", "Pixel 9", "1")), rows)
    }

    @Test
    fun `RP-11 checks and failures per device model, OS and SDK version`() {
        val (columns, rows) = report("RP-11", "from=2027-03-10&to=2027-03-11&time_zone=UTC")
        assertEquals(listOf("device_model", "os_version", "sdk_version", "checks", "failed", "fail_rate", "fraud_attempts"), columns)
        assertEquals(
            listOf(
                listOf("Galaxy S22", "14", "0.9.0", "1", "1", "1.0000", "1"),
                listOf("Pixel 9", "15", "1.0.0", "3", "1", "0.3333", "1"),
                listOf("iPhone 15", "18.1", "1.0.0", "2", "1", "0.5000", "0"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-13 score distributions per month, in tenths, never a score of one person`() {
        val (columns, rows) = report("RP-13", "from=2027-03-01&to=2027-03-31&time_zone=UTC")
        assertEquals(listOf("month", "score", "bucket_from", "bucket_to", "count"), columns)
        assertEquals(
            listOf(
                listOf("2027-03", "match", "0.4", "0.5", "1"),
                listOf("2027-03", "match", "0.7", "0.8", "1"),
                listOf("2027-03", "match", "0.8", "0.9", "1"),
                listOf("2027-03", "match", "0.9", "1.0", "2"),
                listOf("2027-03", "liveness", "0.9", "1.0", "5"),
                listOf("2027-03", "deepfake", "0.0", "0.1", "4"),
                listOf("2027-03", "deepfake", "0.9", "1.0", "1"),
                // The risk score is 0 to 100; 100 itself is in the top tenth.
                listOf("2027-03", "fraud_score", "0", "10", "1"),
                listOf("2027-03", "fraud_score", "10", "20", "1"),
                listOf("2027-03", "fraud_score", "90", "100", "1"),
            ),
            rows,
        )
    }

    @Test
    fun `RP-F1 a bad period, a merchant filter or an unknown report is refused`() {
        fun get(q: String) = mvc.get("/internal/gateway/v1/reports/$q") { header("X-FacePal-Tenant", "sbkb") }
        get("RP-09?from=2027-03-10&to=2027-03-09").andExpect { status { isBadRequest() } }
        get("RP-09?from=2027-03-10&to=2027-03-10&time_zone=Mars/Base").andExpect { status { isBadRequest() } }
        // Face checks are not kept by merchant: a filter would silently mean nothing.
        get("RP-10?from=2027-03-10&to=2027-03-10&merchant_id=mer_001").andExpect { status { isBadRequest() } }
        get("RP-01?from=2027-03-10&to=2027-03-10").andExpect { status { isNotFound() } }
    }
}
