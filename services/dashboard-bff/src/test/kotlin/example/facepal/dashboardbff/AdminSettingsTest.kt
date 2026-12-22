package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Actions
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration

/** AD-05, AD-07 and IN-08 (ADR-0045): the audit log on screen, the bank's settings, maintenance windows. */
@Suppress("UNCHECKED_CAST")
class AdminSettingsTest : BffTest() {
    @Autowired lateinit var actions: Actions

    @Autowired lateinit var audit: AuditLog

    @Autowired lateinit var jdbc: JdbcClient

    private fun idOf(json: String) = Regex("\"id\":\"(act_[^\"]+)\"").find(json)!!.groupValues[1]

    private fun json(b: Browser, path: String): Map<String, Any?> =
        JSONObjectUtils.parse(b.get(path).andExpect { status { isOk() } }.andReturn().response.contentAsString)

    private fun items(m: Map<String, Any?>) = m["items"] as List<Map<String, Any?>>

    private fun propose(b: Browser, action: String, target: String, params: String) =
        b.post("/api/actions", """{"action":"$action","target":"$target","params":$params,"reason":"planned"}""")

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM bank_settings").update()
        jdbc.sql("DELETE FROM maintenance_windows").update()
        TestClock.advance(Duration.ofMinutes(10))
    }

    @Test
    fun `AD-05 the audit log reads newest first, filtered, and reading it is itself recorded`() {
        audit.append("sbka", "u_x_1", listOf("OPS"), "payment.view", "pay_1", "OK", unmasked = true)
        audit.append("sbka", "u_x_2", listOf("FRA"), "action.proposed", "act_9", "PENDING")
        val reader = signIn("u_aud_ad05", "AUD")

        val all = json(reader, "/api/audit")
        val first = items(all).first()
        assertTrue((first["position"] as Number).toLong() > (items(all)[1]["position"] as Number).toLong(), "newest first")
        val shown =
            setOf("position", "id", "at", "user_id", "roles", "event", "object", "outcome", "unmasked", "trace_id", "client_ip", "change")
        assertTrue(first.keys.containsAll(shown - "trace_id" - "change") && shown.containsAll(first.keys), "${first.keys}")
        assertFalse(first.containsKey("hash"))

        val viewed = items(json(reader, "/api/audit?event=payment.view&user=u_x_1"))
        assertEquals(listOf("pay_1"), viewed.map { it["object"] })
        assertEquals(true, viewed.single()["unmasked"])
        assertTrue(audit.recent("sbka", 5).any { it.event == "audit.read" && it.userId == "u_aud_ad05" })

        val from = TestClock.instant().plusSeconds(3600)
        assertEquals(emptyList<Any>(), items(json(reader, "/api/audit?from=$from&user=${reader.userId}")))
        reader.get("/api/audit?from=yesterday").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
        reader.get("/api/audit?event=DROP TABLE").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
        signIn("u_ops_ad05", "OPS").get("/api/audit").andExpect { status { isForbidden() } }
        json(signIn("u_cmp_ad05", "CMP"), "/api/audit")
    }

    @Test
    fun `AD-07 the bank's settings change only once a second administrator approves, and roll back the same way`() {
        val maker = signIn("u_adm_ad07a", "ADM")
        val checker = signIn("u_adm_ad07b", "ADM")
        val none = json(maker, "/api/admin/settings")
        assertNull(none["current"])
        assertEquals(listOf("change_bank_settings"), none["allowed_actions"])

        val v1 = """{"name":"Sandbox Bank A","time_zone":"Asia/Hebron","currencies":["ILS","JOD","USD"],
            "business_days":["SUN","MON","TUE","WED","THU"],"holidays":[{"date":"2026-12-25","name":"Christmas"}],
            "work_start":"08:00","work_end":"16:00"}"""
        propose(maker, "change_bank_settings", "settings", v1.replace("Asia/Hebron", "Mars/Olympus")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_PARAMETER:time_zone") }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("\"USD\"", "\"XXY\"")).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:currencies") }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("\"SUN\"", "\"SUNDAY\"")).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:business_days") }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("2026-12-25", "25/12/2026")).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:holidays") }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("08:00", "8 am")).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:work_start") }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("16:00", "07:00")).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:work_end") }
        }
        listOf("unmasked_views_per_day" to "5", "export_approval_rows" to "60000", "export_approval_rows" to "\"100\"").forEach { (k, v) ->
            propose(maker, "change_bank_settings", "settings", v1.replace("{\"name\"", "{\"$k\":$v,\"name\"")).andExpect {
                jsonPath("$.code") { value("INVALID_PARAMETER:$k") }
            }
        }
        propose(maker, "change_bank_settings", "settings", v1.replace("\"name\"", "\"logo\"")).andExpect {
            jsonPath("$.code") { value("UNKNOWN_PARAMETER:logo") }
        }
        propose(maker, "change_bank_settings", "bank", v1).andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }

        val first = idOf(propose(maker, "change_bank_settings", "settings", v1).andReturn().response.contentAsString)
        assertNull(json(maker, "/api/admin/settings")["current"], "an unapproved change has no effect")
        checker.post("/api/actions/$first/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        val one = json(maker, "/api/admin/settings")["current"] as Map<String, Any?>
        assertEquals(1, (one["version"] as Number).toInt())
        assertEquals("Asia/Hebron", (one["settings"] as Map<String, Any?>)["time_zone"])
        assertEquals(first, one["action_id"])

        val second =
            idOf(
                propose(
                    maker,
                    "change_bank_settings",
                    "settings",
                    v1.replace("Sandbox Bank A", "Bank A"),
                ).andReturn().response.contentAsString,
            )
        checker.post("/api/actions/$second/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        propose(maker, "change_bank_settings", "settings", """{"rollback_to":7}""").andExpect {
            jsonPath("$.code") { value("UNKNOWN_VERSION") }
        }
        val back = idOf(propose(maker, "change_bank_settings", "settings", """{"rollback_to":1}""").andReturn().response.contentAsString)
        checker.post("/api/actions/$back/approve").andExpect { jsonPath("$.status") { value("DONE") } }

        val now = json(maker, "/api/admin/settings")
        val current = now["current"] as Map<String, Any?>
        assertEquals(3, (current["version"] as Number).toInt())
        assertEquals(1, (current["rolled_back_from"] as Number).toInt())
        assertEquals("Sandbox Bank A", (current["settings"] as Map<String, Any?>)["name"])
        assertEquals(listOf(3, 2, 1), (now["history"] as List<Map<String, Any?>>).map { (it["version"] as Number).toInt() })
        assertTrue(audit.recent("sbka", 10).any { it.event == "settings.changed" && it.obj == "v3:$back" && it.outcome == "ROLLED_BACK" })
        // AD-05: before and after, only what differs.
        val shown = items(json(checker, "/api/audit?event=settings.changed")).first()["change"]
        assertEquals(mapOf("before" to mapOf("name" to "Bank A"), "after" to mapOf("name" to "Sandbox Bank A")), shown)

        assertEquals(emptyList<String>(), json(signIn("u_aud_ad07", "AUD"), "/api/admin/settings")["allowed_actions"])
        signIn("u_ops_ad07", "OPS").get("/api/admin/settings").andExpect { status { isForbidden() } }
    }

    @Test
    fun `BR-13 an approved calendar goes to both clocks of the cell, signed by maker and checker, before it is in force`() {
        val maker = signIn("u_adm_br13a", "ADM")
        val checker = signIn("u_adm_br13b", "ADM")
        val v1 = """{"name":"Bank A","time_zone":"Asia/Hebron","currencies":["ILS"],"business_days":["SUN","MON"],
            "holidays":[{"date":"2026-12-25","name":"Christmas"}],"work_start":"08:00","work_end":"16:00"}"""
        val id = idOf(propose(maker, "change_bank_settings", "settings", v1).andReturn().response.contentAsString)
        val before = gateway.calls.size
        gateway.answer("/calendars/fraud", 503, """{"code":"UNAVAILABLE"}""")
        checker.post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("EXECUTING") } }
        assertNull(json(maker, "/api/admin/settings")["current"], "not in force until the cell has it")

        TestClock.advance(Duration.ofSeconds(40))
        actions.resumeStuck()
        assertEquals(
            1,
            ((json(signIn("u_adm_br13a", "ADM"), "/api/admin/settings")["current"] as Map<String, Any?>)["version"] as Number).toInt(),
        )
        val sent = gateway.calls.drop(before).filter { it.method == "PUT" }
        assertEquals(listOf("/calendars/exceptions", "/calendars/fraud", "/calendars/exceptions", "/calendars/fraud"), sent.map { it.path })
        assertEquals(1, sent.map { it.body }.distinct().size, "every attempt sends the same calendar")
        val body = JSONObjectUtils.parse(sent.last().body)
        assertEquals(setOf("approved_at", "time_zone", "business_days", "holidays", "work_start", "work_end"), body.keys)
        assertEquals(listOf("2026-12-25"), body["holidays"], "dates only")
        sent.forEach {
            assertEquals(id, it.headers["idempotency-key"])
            assertTrue(it.headers.containsKey("x-facepal-actor") && it.headers.containsKey("x-facepal-checker"))
        }
    }

    @Test
    fun `BR-13 a version without working hours cannot be rolled back to`() {
        jdbc.sql(
            """
            INSERT INTO bank_settings (tenant_id, version, settings, action_id, created_at) VALUES
              ('sbka', 1, '{"name":"A","time_zone":"UTC","currencies":["ILS"],"business_days":["SUN"],"holidays":[]}', 'act_old1', now()),
              ('sbka', 2, '{"name":"B","time_zone":"UTC","currencies":["ILS"],"business_days":["SUN"],"holidays":[]}', 'act_old2', now())
            """.trimIndent(),
        ).update()
        propose(signIn("u_adm_br13c", "ADM"), "change_bank_settings", "settings", """{"rollback_to":1}""").andExpect {
            jsonPath("$.code") { value("VERSION_INCOMPLETE") }
        }
    }

    @Test
    fun `IN-08 inside a declared window the service shows maintenance beside what was measured`() {
        var eng = signIn("u_eng_in08a", "ENG")
        val start = TestClock.instant().plusSeconds(3600)
        val end = start.plusSeconds(7200)
        val window = """{"starts_at":"$start","ends_at":"$end"}"""
        propose(eng, "schedule_maintenance", "Bad Name!", window).andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }
        propose(eng, "schedule_maintenance", "connector", """{"starts_at":"$end","ends_at":"$start"}""").andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:ends_at") }
        }
        propose(
            eng,
            "schedule_maintenance",
            "connector",
            """{"starts_at":"$start","ends_at":"${start.plus(Duration.ofDays(4))}"}""",
        ).andExpect {
            jsonPath("$.code") { value("INVALID_PARAMETER:ends_at") }
        }
        val id = idOf(
            propose(eng, "schedule_maintenance", "connector", window).andExpect { jsonPath("$.status") { value("PENDING") } }
                .andReturn().response.contentAsString,
        )
        signIn("u_eng_in08b", "ENG").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }

        val listed = json(signIn("u_ops_in08", "OPS"), "/api/integrations/maintenance")
        val w = items(listed).single()
        assertEquals("connector", w["service"])
        assertEquals("SCHEDULED", w["state"])
        assertEquals(emptyList<String>(), listed["allowed_actions"])
        assertEquals(listOf("schedule_maintenance", "cancel_maintenance"), json(eng, "/api/integrations/maintenance")["allowed_actions"])

        val cell = """{"items":[{"service":"connector","state":"DOWN","state_reason":"NO_ANSWER","error_rate":"0.0000","answers":0}]}"""
        gateway.answer("/integrations/status", 200, cell)
        eng.get("/api/integrations/status").andExpect { jsonPath("$.items[1].maintenance") { doesNotExist() } }

        TestClock.advance(Duration.ofMinutes(90))
        eng = signIn("u_eng_in08a", "ENG") // the session went idle meanwhile
        gateway.answer("/integrations/status", 200, cell)
        eng.get("/api/integrations/status").andExpect {
            jsonPath("$.items[1].state") { value("DOWN") }
            jsonPath("$.items[1].maintenance.id") { value(w["id"]) }
            jsonPath("$.items[1].maintenance.ends_at") { value(end.toString()) }
        }
        assertEquals("ACTIVE", items(json(eng, "/api/integrations/maintenance")).single()["state"])

        // Ending a window early hides nothing, so it needs no second engineer.
        eng.post("/api/actions", """{"action":"cancel_maintenance","target":"${w["id"]}","params":{},"reason":"done early"}""").andExpect {
            jsonPath("$.status") { value("DONE") }
        }
        gateway.answer("/integrations/status", 200, cell)
        eng.get("/api/integrations/status").andExpect { jsonPath("$.items[1].maintenance") { doesNotExist() } }
        assertEquals("CANCELLED", items(json(eng, "/api/integrations/maintenance")).single()["state"])
        eng.post("/api/actions", """{"action":"cancel_maintenance","target":"${w["id"]}","params":{},"reason":"again"}""").andExpect {
            jsonPath("$.code") { value("WINDOW_OVER") }
        }
    }
}
