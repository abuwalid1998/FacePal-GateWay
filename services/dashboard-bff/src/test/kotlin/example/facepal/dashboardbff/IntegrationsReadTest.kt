package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration

/** The integration status page and health strip (BRD IN-01, ADR-0029) as the BFF serves them. */
class IntegrationsReadTest : BffTest() {
    @org.springframework.beans.factory.annotation.Autowired
    lateinit var jdbc: org.springframework.jdbc.core.simple.JdbcClient

    private val mapper = com.fasterxml.jackson.databind.ObjectMapper()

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
            "thresholds":{"match_min":0.9},"sdk_key_ref":"vault:kv/sdk","version":3,"changed_at":"2026-12-19T10:00:00Z"}"""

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

    private val history =
        """{"items":[
             {"version":2,"rollout_percent":10,"cohorts":["staff"],"kill_switch":false,"changed_at":"2027-01-12T09:15:00Z",
              "changed_by":"u_eng_1","approved_by":"u_frm_1","note":"x"},
             {"version":1,"rollout_percent":1,"cohorts":["staff"],"kill_switch":false,"changed_at":"2027-01-05T09:15:00Z",
              "changed_by":"u_eng_1","approved_by":"u_frm_2"}
           ],"next_cursor":"1"}"""

    @Test
    fun `IN-05 the engineer, the fraud manager and the auditor see the rollout's history page by page`() {
        for (role in listOf("ENG", "FRM", "AUD")) {
            gateway.answer("/sdk/settings/history", 200, history)
            signIn("u_${role.lowercase()}_in05", role).get("/api/integrations/sdk/history?limit=2&cursor=3&other=x").andExpect {
                status { isOk() }
                jsonPath("$.items[0].version") { value(2) }
                jsonPath("$.items[0].rollout_percent") { value(10) }
                jsonPath("$.items[0].cohorts[0]") { value("staff") }
                jsonPath("$.items[0].changed_by") { value("u_eng_1") }
                jsonPath("$.items[0].approved_by") { value("u_frm_1") }
                jsonPath("$.items[0].changed_at") { value("2027-01-12T09:15:00Z") }
                jsonPath("$.items[0].note") { doesNotExist() }
                jsonPath("$.next_cursor") { value("1") }
            }
            org.junit.jupiter.api.Assertions.assertEquals("limit=2&cursor=3", gateway.calls.last().query)
        }
        for (role in listOf("VWR", "OPS", "CMP", "CSA")) {
            signIn("u_${role.lowercase()}_in05no", role).get("/api/integrations/sdk/history").andExpect { status { isForbidden() } }
        }
    }

    private val devices =
        """{"as_of":"2027-01-12T10:00:00Z","days":30,"devices":120,"not_reported":20,"device_id":"dev_x",
            "by_settings_version":[{"version":3,"devices":70,"device_ids":["dev_a"]},{"version":2,"devices":30}],
            "by_sdk_version":[{"sdk_version":"1.5.0","devices":90},{"sdk_version":"1.2.0","devices":30}]}"""

    @Test
    fun `IN-09 the engineer, the fraud manager and the auditor see how many phones hold each rollout version`() {
        for (role in listOf("ENG", "FRM", "AUD")) {
            gateway.answer("/sdk/devices/summary", 200, devices)
            signIn("u_${role.lowercase()}_in09dev", role).get("/api/integrations/sdk/devices").andExpect {
                status { isOk() }
                jsonPath("$.devices") { value(120) }
                jsonPath("$.days") { value(30) }
                jsonPath("$.as_of") { value("2027-01-12T10:00:00Z") }
                jsonPath("$.not_reported") { value(20) }
                jsonPath("$.by_settings_version[0].version") { value(3) }
                jsonPath("$.by_settings_version[0].devices") { value(70) }
                jsonPath("$.by_sdk_version[1].sdk_version") { value("1.2.0") }
                // Counts only: nothing that names a phone reaches the page.
                jsonPath("$.device_id") { doesNotExist() }
                jsonPath("$.by_settings_version[0].device_ids") { doesNotExist() }
            }
        }
        for (role in listOf("VWR", "OPS", "CMP", "CSA")) {
            signIn("u_${role.lowercase()}_in09devno", role).get("/api/integrations/sdk/devices").andExpect { status { isForbidden() } }
        }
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

    @Test
    fun `IN-04 the engineer is offered the rollout change, the fraud manager and the auditor are not`() {
        for ((role, offered) in listOf("ENG" to 1, "FRM" to 0, "AUD" to 0)) {
            gateway.answer("/sdk/settings", 200, sdk)
            signIn("u_${role.lowercase()}_in04", role).get("/api/integrations/sdk").andExpect {
                status { isOk() }
                jsonPath("$.version") { value(3) }
                jsonPath("$.changed_at") { value("2026-12-19T10:00:00Z") }
                jsonPath("$.allowed_actions.length()") { value(offered) }
            }
        }
    }

    private val change =
        """{"action":"change_sdk_settings","target":"sdk","reason":"staff step passed its gates",
            "params":{"version":3,"min_version":"1.4.0","rollout_percent":1,"cohorts":["staff"],"kill_switch":false}}"""

    @Test
    fun `IN-04 an engineer's rollout change waits for a fraud manager, then reaches the gateway as a PUT with the rollout only`() {
        val id = mapper.readTree(
            signIn("u_eng_in04a", "ENG").post("/api/actions", change).andExpect {
                status { isCreated() }
                jsonPath("$.status") { value("PENDING") }
            }.andReturn().response.contentAsString,
        )["id"].asText()
        assert(gateway.calls.none { it.method == "PUT" }) { "nothing is sent before approval" }
        signIn("u_eng_in04b", "ENG").post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        gateway.answer("/sdk/settings", 200, sdk)
        signIn("u_frm_in04", "FRM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        val call = gateway.calls.last()
        assert(call.method == "PUT" && call.path == "/sdk/settings") { call }
        val body = mapper.readTree(call.body)
        assert(body.fieldNames().asSequence().toSet() == setOf("version", "min_version", "rollout_percent", "cohorts", "kill_switch")) {
            call.body
        }
        assert(body["rollout_percent"].asInt() == 1 && body["cohorts"][0].asText() == "staff" && body["version"].asInt() == 3)
        assert(call.headers.keys.any { it.equals("X-FacePal-Checker", ignoreCase = true) })
    }

    @Test
    fun `IN-04 a rollout change outside the rules is refused before anyone is asked to approve`() {
        val user = signIn("u_eng_in04c", "ENG")
        for (params in listOf(
            """{"version":3,"min_version":"1.4.0","rollout_percent":120,"cohorts":[],"kill_switch":false}""",
            """{"version":3,"min_version":"1.4.0","rollout_percent":1,"cohorts":["Bank Staff"],"kill_switch":false}""",
            """{"version":3,"min_version":"1.4.0","rollout_percent":1,"cohorts":["staff","staff"],"kill_switch":false}""",
            """{"min_version":"1.4.0","rollout_percent":1,"cohorts":[],"kill_switch":false}""",
            """{"version":3,"min_version":"1.4.0","rollout_percent":1,"cohorts":[],"kill_switch":"no"}""",
            """{"version":3,"min_version":"1.4.0","rollout_percent":1,"cohorts":[],"kill_switch":false,"face_check":{"min_match":"0.50"}}""",
        )) {
            user.post("/api/actions", """{"action":"change_sdk_settings","target":"sdk","reason":"x","params":$params}""").andExpect {
                status { isBadRequest() }
            }
        }
        signIn("u_aud_in04", "AUD").post("/api/actions", change).andExpect { status { isForbidden() } }
    }

    private val settings =
        """{"service":"iburaq","version":2,"settings":{"participant_id":"PS-0077","bank_bic":"SBKAPS22"},"testable":true,
            "changed_at":"2026-12-19T10:00:00Z","changed_by":"u_eng_1","approved_by":"u_eng_2","smuggled":"x",
            "fields":[{"name":"participant_id","type":"text","required":true,"applied":false,"smuggled":"x"},
                      {"name":"assurance_level","type":"choice","required":false,"applied":false,"options":["low","high"]}]}"""

    @Test
    fun `IN-04 an engineer reads a connection's settings with the form's fields, an auditor without the action, others not at all`() {
        for ((role, offered) in listOf("ENG" to 1, "AUD" to 0)) {
            gateway.answer("/integrations/iburaq/settings", 200, settings)
            signIn("u_${role.lowercase()}_in04s", role).get("/api/integrations/settings/iburaq").andExpect {
                status { isOk() }
                jsonPath("$.settings.bank_bic") { value("SBKAPS22") }
                jsonPath("$.version") { value(2) }
                jsonPath("$.fields[0].smuggled") { doesNotExist() }
                jsonPath("$.fields[1].options[1]") { value("high") }
                jsonPath("$.smuggled") { doesNotExist() }
                jsonPath("$.allowed_actions.length()") { value(offered) }
            }
        }
        signIn("u_ops_in04s", "OPS").get("/api/integrations/settings/iburaq").andExpect { status { isForbidden() } }
        signIn("u_aud_in04t", "AUD").get("/api/integrations/settings/iburaq/connection").andExpect { status { isForbidden() } }
        signIn("u_eng_in04t", "ENG").get("/api/integrations/settings/IBURAQ..").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `IN-04 IN-05 a settings change waits for a second engineer, and the audit log keeps the values`() {
        val values = """{"participant_id":"PS-0077","bank_bic":"SBKAPS22","slow_after_seconds":"20"}"""
        val change =
            """{"action":"change_integration","target":"iburaq","reason":"iBURAQ is slower at night",
                "params":{"version":2,"settings":$values}}"""
        val maker = signIn("u_eng_in05a", "ENG")
        val id = mapper.readTree(
            maker.post("/api/actions", change).andExpect {
                status { isCreated() }
            }.andReturn().response.contentAsString,
        )["id"]
            .asText()
        assert(gateway.calls.none { it.method == "PUT" }) { "an unapproved change is not applied" }
        maker.post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        gateway.answer("/integrations/iburaq/settings", 200, settings)
        signIn("u_eng_in05b", "ENG").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        val body = mapper.readTree(gateway.calls.last { it.method == "PUT" }.body)
        assert(body["version"].asInt() == 2 && body["settings"]["slow_after_seconds"].asText() == "20") { body }
        val kept = jdbc.sql("SELECT change_values FROM audit_log WHERE user_id = 'u_eng_in05a' AND event = 'action.proposed'")
            .query(String::class.java).single()
        assert("slow_after_seconds" in kept) { kept }
    }

    @Test
    fun `IN-06 a secret in a proposed setting is refused before it is stored or shown to anyone`() {
        val secret = "password=" + java.util.UUID.randomUUID()
        val user = signIn("u_eng_in06", "ENG")
        val answer = user.post(
            "/api/actions",
            """{"action":"change_integration","target":"iburaq","reason":"x","params":{"version":0,"settings":{"connector_reference":"$secret"}}}""",
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_PARAMETER:settings") }
        }.andReturn().response.contentAsString
        assert(secret !in answer)
        assert(jdbc.sql("SELECT count(*) FROM actions WHERE params LIKE '%password=%'").query(Int::class.java).single() == 0)
    }

    @Test
    fun `IN-04 the connection test tells what it found and is audited`() {
        gateway.answer(
            "/integrations/iburaq/connection",
            200,
            """{"service":"iburaq","checked":"connector","ok":false,"latency_ms":2000,"checked_at":"2026-12-19T10:00:00Z"}""",
        )
        val user = signIn("u_eng_in04u", "ENG")
        user.get("/api/integrations/settings/iburaq/connection").andExpect { jsonPath("$.ok") { value(false) } }
        val row = jdbc.sql("SELECT event || ' ' || outcome FROM audit_log WHERE user_id = 'u_eng_in04u' ORDER BY position DESC LIMIT 1")
            .query(String::class.java).single()
        assert(row == "integration.tested FAILED") { row }
        gateway.answer("/integrations/idplus/connection", 409, """{"code":"NOT_TESTABLE"}""")
        user.get("/api/integrations/settings/idplus/connection").andExpect { jsonPath("$.code") { value("NOT_TESTABLE") } }
    }
}
