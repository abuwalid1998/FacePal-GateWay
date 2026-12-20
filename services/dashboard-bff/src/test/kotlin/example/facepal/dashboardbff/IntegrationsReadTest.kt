package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration

/** The integration status page and health strip (BRD IN-01, ADR-0029) as the BFF serves them. */
class IntegrationsReadTest : BffTest() {
    private val cell =
        """{"items":[
             {"service":"connector","state":"OPERATIONAL","since":"2026-12-01T08:00:00Z","checked_at":"2026-12-01T09:00:00Z",
              "last_success_at":"2026-12-01T09:00:00Z","latency_ms_p95":40,"error_rate":"0.0000","answers":10,"probe_url":"https://x"},
             {"service":"iburaq","state":"DOWN","state_reason":"NO_PACS002","since":"2026-12-01T08:58:00Z","error_rate":"0.0000",
              "answers":0,"unknown_count":4},
             {"service":"gateway","state":"OPERATIONAL","error_rate":"0.0000","answers":0},
             {"service":"Bad Name!","state":"OPERATIONAL","error_rate":"0.0000","answers":0}
           ],"next_cursor":null}"""

    // Clear the BFF's 5-minute memory of other tests' gateway calls.
    @BeforeEach
    fun quiet() = TestClock.advance(Duration.ofMinutes(10))

    @Test
    fun `IN-01 the page shows the gateway as the BFF measured it, then the cell's own figures`() {
        gateway.answer("/integrations/status", 200, cell)
        signIn("u_vwr_in01", "VWR").get("/api/integrations/status").andExpect {
            status { isOk() }
            jsonPath("$.reported") { value(true) }
            jsonPath("$.items.length()") { value(3) }
            jsonPath("$.items[0].service") { value("gateway") }
            jsonPath("$.items[0].state") { value("OPERATIONAL") }
            jsonPath("$.items[0].answers") { value(1) }
            jsonPath("$.items[0].error_rate") { value("0.0000") }
            jsonPath("$.items[1].service") { value("connector") }
            jsonPath("$.items[1].latency_ms_p95") { value(40) }
            jsonPath("$.items[1].probe_url") { doesNotExist() }
            jsonPath("$.items[2].state_reason") { value("NO_PACS002") }
            jsonPath("$.items[2].unknown_count") { value(4) }
        }
        assert(gateway.calls.single().path == "/integrations/status")
    }

    @Test
    fun `IN-02 when the gateway stops answering, the gateway is red and the rest is not reported`() {
        val user = signIn("u_ops_in02", "OPS")
        repeat(2) { gateway.answer("/integrations/status", 503, """{"code":"UNAVAILABLE"}""") }
        user.get("/api/integrations/status")
        user.get("/api/integrations/status").andExpect {
            status { isOk() }
            jsonPath("$.reported") { value(false) }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].service") { value("gateway") }
            jsonPath("$.items[0].state") { value("DOWN") }
            jsonPath("$.items[0].state_reason") { value("NO_ANSWER") }
            jsonPath("$.items[0].error_rate") { value("1.0000") }
        }
        TestClock.advance(Duration.ofSeconds(90))
        gateway.answer("/integrations/status", 200, cell)
        signIn("u_ops_in02b", "OPS").get("/api/integrations/status").andExpect {
            jsonPath("$.items[0].state") { value("DEGRADED") }
            jsonPath("$.items[0].state_reason") { value("ERRORS") }
            jsonPath("$.reported") { value(true) }
        }
    }

    @Test
    fun `IN-01 every role sees integration status`() {
        for (role in listOf("ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE")) {
            gateway.answer("/integrations/status", 200, cell)
            signIn("u_${role.lowercase()}_in01all", role).get("/api/integrations/status").andExpect { status { isOk() } }
        }
    }

    private val sdk =
        """{"min_version":"1.4.0","rollout_percent":0,"cohorts":["staff"],"kill_switch":false,"fallback":"bank-confirmation",
            "face_check":{"min_match":"0.90","min_liveness":"0.90","min_rppg":"0.60","max_deepfake":"0.10","note":"x"},
            "thresholds":{"match_min":0.9},"sdk_key_ref":"vault:kv/sdk"}"""

    @Test
    fun `IN-09 the engineer, the fraud manager and the auditor see the SDK rollout the bank's app is signed`() {
        for (role in listOf("ENG", "FRM", "AUD")) {
            gateway.answer("/sdk/settings", 200, sdk)
            signIn("u_${role.lowercase()}_in09", role).get("/api/integrations/sdk").andExpect {
                status { isOk() }
                jsonPath("$.min_version") { value("1.4.0") }
                jsonPath("$.rollout_percent") { value(0) }
                jsonPath("$.cohorts[0]") { value("staff") }
                jsonPath("$.kill_switch") { value(false) }
                jsonPath("$.fallback") { value("bank-confirmation") }
                jsonPath("$.face_check.min_liveness") { value("0.90") }
                jsonPath("$.face_check.note") { doesNotExist() }
                jsonPath("$.thresholds") { doesNotExist() }
                jsonPath("$.sdk_key_ref") { doesNotExist() }
            }
        }
        assert(gateway.calls.all { it.path == "/sdk/settings" })
    }

    @Test
    fun `IN-09 roles the BRD does not give Mobile SDK settings are refused`() {
        for (role in listOf("VWR", "OPS", "CMP", "CSA")) {
            signIn("u_${role.lowercase()}_in09no", role).get("/api/integrations/sdk").andExpect { status { isForbidden() } }
        }
        assert(gateway.calls.none { it.path == "/sdk/settings" })
    }

    @Test
    fun `IN-09 when the gateway cannot say, the page is told so and nothing is guessed`() {
        gateway.answer("/sdk/settings", 503, """{"code":"UNAVAILABLE"}""")
        signIn("u_eng_in09down", "ENG").get("/api/integrations/sdk").andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("GATEWAY_UNAVAILABLE") }
        }
    }
}
