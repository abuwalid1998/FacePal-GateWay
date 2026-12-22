package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.notify.CellNotifier
import example.facepal.dashboardbff.notify.Route
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Duration
import java.time.Instant
import java.time.LocalTime

/** NT-02 (ADR-0046): routes per role and severity to the bank's email, SMS and chat, through the bank's relay. */
@Suppress("UNCHECKED_CAST")
class NotificationRoutesTest : BffTest() {
    @Autowired lateinit var cell: CellNotifier

    @Autowired lateinit var jdbc: JdbcClient

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM bank_settings").update()
        jdbc.sql("DELETE FROM notification_deliveries").update()
        jdbc.sql("DELETE FROM notification_routes").update()
        jdbc.sql("DELETE FROM maintenance_windows").update()
        relay.down = false
        relay.bodies.clear()
        TestClock.advance(Duration.ofMinutes(30))
    }

    private val routes =
        """{"routes":[
            {"recipient":"ENG_ON_CALL","min_severity":"CRITICAL","channels":["SMS"],"reference":"eng-rota","language":"ar"},
            {"recipient":"ENG","min_severity":"HIGH","channels":["EMAIL","CHAT"],"reference":"eng-team","language":"en"},
            {"recipient":"OPS","min_severity":"CRITICAL","channels":["EMAIL"],"reference":"ops-list","language":"en"}]}"""

    private fun change(params: String, maker: String, checker: String): String {
        val made =
            signIn(
                maker,
                "ADM",
            ).post("/api/actions", """{"action":"change_notification_routes","target":"routes","params":$params,"reason":"rota"}""")
                .andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val id = Regex("\"id\":\"(act_[^\"]+)\"").find(made)!!.groupValues[1]
        signIn(checker, "ADM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        return id
    }

    private fun poll(exceptions: String = "", status: String = "") {
        gateway.answer("/fraud/alerts", 200, """{"items":[]}""")
        gateway.answer("/exceptions", 200, """{"items":[$exceptions]}""")
        gateway.answer("/integrations/status", 200, """{"items":[$status]}""")
        cell.poll()
    }

    private fun sent(within: Duration, what: (Map<String, Any?>) -> Boolean): Map<String, Any?> {
        val until = System.nanoTime() + within.toNanos()
        while (System.nanoTime() < until) {
            relay.bodies.map { JSONObjectUtils.parse(it) }.firstOrNull(what)?.let { return it }
            Thread.sleep(200)
        }
        throw AssertionError("nothing sent within $within: ${relay.bodies}")
    }

    @Test
    fun `NT-02 routes change as a whole table only once a second administrator approves`() {
        val maker = signIn("u_adm_nt02a", "ADM")
        val bad =
            mapOf(
                "a person's address" to routes.replace("ops-list", "rana@bank.example"),
                "a phone number" to routes.replace("ops-list", "0599123456"),
                "an unknown recipient" to routes.replace("\"OPS\"", "\"JANITOR\""),
                "an unknown channel" to routes.replace("\"CHAT\"", "\"FAX\""),
                "no channel" to routes.replace("[\"SMS\"]", "[]"),
                "half a quiet time" to routes.replace("\"language\":\"ar\"", "\"language\":\"ar\",\"quiet_from\":\"22:00\""),
                "an unknown language" to routes.replace("\"ar\"", "\"fr\""),
            )
        bad.forEach { (why, params) ->
            maker.post("/api/actions", """{"action":"change_notification_routes","target":"routes","params":$params,"reason":"r"}""")
                .andExpect {
                    status { isBadRequest() }
                    jsonPath("$.code") { value("INVALID_PARAMETER:routes") }
                }
            assertTrue(why.isNotEmpty())
        }
        maker.post("/api/actions", """{"action":"change_notification_routes","target":"other","params":$routes,"reason":"r"}""")
            .andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }

        val actionId = change(routes, "u_adm_nt02a", "u_adm_nt02b")
        val read = JSONObjectUtils.parse(
            signIn("u_aud_nt02", "AUD").get("/api/admin/notification-routes").andReturn().response.contentAsString,
        )
        val current = read["current"] as Map<String, Any?>
        assertEquals(actionId, current["action_id"])
        assertEquals(3, (current["routes"] as List<*>).size)
        assertEquals(emptyList<String>(), read["allowed_actions"], "AUD reads, never changes")
        signIn("u_ops_nt02", "OPS").get("/api/admin/notification-routes").andExpect { status { isForbidden() } }
    }

    @Test
    fun `NT-02 a critical alert reaches the on-call role by SMS within 60 seconds, in the route's language`() {
        change(routes, "u_adm_nt02c", "u_adm_nt02d")
        poll(status = """{"service":"buraq_rtgs","state":"DOWN","since":"${TestClock.now}"}""")
        val sms = sent(Duration.ofSeconds(60)) { it["channel"] == "SMS" && it["object_id"] == "buraq_rtgs" }
        assertEquals("eng-rota", sms["reference"])
        assertEquals("CRITICAL", sms["severity"])
        assertEquals("integration.down", sms["code"])
        assertEquals("ar", sms["language"])
        assertTrue((sms["text"] as String).contains("buraq_rtgs") && (sms["text"] as String).any { it in '\u0600'..'\u06FF' }, "Arabic")
        assertTrue((sms["link"] as String).endsWith("/integrations"))
        assertTrue((sms["message_id"] as String).startsWith("msg_"))
        val email = sent(Duration.ofSeconds(10)) { it["channel"] == "EMAIL" && it["object_id"] == "buraq_rtgs" }
        assertEquals("eng-team", email["reference"])
        assertEquals("en", email["language"])
        sent(Duration.ofSeconds(10)) { it["channel"] == "CHAT" && it["object_id"] == "buraq_rtgs" }

        poll(
            exceptions =
            """{"id":"exc_nt02","type":"EX-04","payment_id":"pay_secret_9","status":"OPEN","raised_at":"${TestClock.now}","amount":"77.00","currency":"ILS"}""",
        )
        Thread.sleep(6000)
        assertFalse(relay.bodies.any { it.contains("exc_nt02") }, "OPS asked for critical only; EX-04 is high")
        assertFalse(relay.bodies.any { it.contains("pay_secret") || it.contains("77.00") }, "codes and IDs only")
    }

    @Test
    fun `NT-02 in a route's quiet hours only a critical message goes at once, the rest when they end`() {
        val zone = java.time.ZoneId.of("Asia/Hebron")
        val r = Route("ENG", "NORMAL", listOf("EMAIL"), "eng-team", "en", LocalTime.of(22, 0), LocalTime.of(7, 0))
        fun at(severity: String, now: String) = r.sendAt(severity, Instant.parse(now), zone).toString()
        // Hebron is two hours ahead of UTC in winter.
        assertEquals("2026-12-23T05:00:00Z", at("HIGH", "2026-12-22T20:00:00Z"), "22:00: until 07:00 tomorrow")
        assertEquals("2026-12-22T05:00:00Z", at("NORMAL", "2026-12-22T01:30:00Z"), "03:30: until 07:00 today")
        assertEquals("2026-12-22T05:00:00Z", at("HIGH", "2026-12-22T05:00:00Z"), "07:00: at once")
        assertEquals("2026-12-22T20:00:00Z", at("CRITICAL", "2026-12-22T20:00:00Z"))
        val noon = r.copy(quietFrom = LocalTime.of(12, 0), quietTo = LocalTime.of(13, 0))
        assertEquals("2026-12-22T11:00:00Z", noon.sendAt("HIGH", Instant.parse("2026-12-22T10:30:00Z"), zone).toString())

        // Through a proposed route: quiet all day but the minute that just passed.
        val now = LocalTime.ofInstant(TestClock.now, java.time.ZoneOffset.UTC).withSecond(0).withNano(0)
        val quiet = """{"routes":[{"recipient":"OPS","min_severity":"NORMAL","channels":["EMAIL"],"reference":"ops-list","language":"en",
            "quiet_from":"$now","quiet_to":"${now.minusMinutes(1)}"}]}"""
        change(quiet, "u_adm_quiet1", "u_adm_quiet2")
        poll(
            exceptions =
            """{"id":"exc_quiet","type":"EX-04","payment_id":"pay_q","status":"OPEN","raised_at":"${TestClock.now}","amount":"1.00","currency":"ILS"}""",
        )
        val wait = jdbc.sql(
            "SELECT extract(epoch FROM d.next_at - d.created_at) FROM notification_deliveries d JOIN notifications n ON n.id = d.notification_id WHERE n.object_id = 'exc_quiet'",
        ).query(Double::class.java).single()
        assertTrue(wait > 23 * 3600, "waits $wait seconds")
    }

    @Test
    fun `NT-02 a relay that does not answer delays a message and never loses it`() {
        change(routes, "u_adm_nt02e", "u_adm_nt02f")
        relay.down = true
        poll(status = """{"service":"idplus","state":"DOWN","since":"${TestClock.now}"}""")
        Thread.sleep(6000)
        assertFalse(relay.bodies.any { it.contains("idplus") })
        val pending =
            jdbc.sql(
                "SELECT count(*) FROM notification_deliveries d JOIN notifications n ON n.id = d.notification_id WHERE n.object_id = 'idplus' AND d.status = 'PENDING' AND d.attempts > 0",
            )
                .query(Long::class.java).single()
        assertTrue(pending > 0, "kept, with an attempt counted")
        relay.down = false
        TestClock.advance(Duration.ofMinutes(10))
        sent(Duration.ofSeconds(60)) { it["channel"] == "SMS" && it["object_id"] == "idplus" }
    }
}
