package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.notify.CellNotifier
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Duration

/**
 * NT-01, NT-03 and IN-08 (ADR-0046): fraud alerts, exceptions and services Down, read from the
 * cell, tell the BRD's first party; what nobody acknowledges escalates by the service-level
 * table; nothing is raised for a service inside a maintenance window.
 */
@Suppress("UNCHECKED_CAST")
class AlertNotificationsTest : BffTest() {
    @Autowired lateinit var cell: CellNotifier

    @Autowired lateinit var jdbc: JdbcClient

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM maintenance_windows").update()
        TestClock.advance(Duration.ofMinutes(30))
    }

    private fun items(list: String) = """{"items":[$list]}"""

    /** One read of the cell: what it lists now, then the notifications it makes. */
    private fun poll(alerts: String = "", exceptions: String = "", status: String = "") {
        gateway.answer("/fraud/alerts", 200, items(alerts))
        gateway.answer("/exceptions", 200, items(exceptions))
        gateway.answer("/integrations/status", 200, items(status))
        cell.poll()
    }

    private fun mine(b: Browser, objectId: String): List<Map<String, Any?>> =
        (JSONObjectUtils.parse(b.get("/api/notifications").andReturn().response.contentAsString)["items"] as List<Map<String, Any?>>)
            .filter { it["object_id"] == objectId }

    /** Who a notification went to, in-app or not: contacts exist only as routes to the bank's channels. */
    private fun recipients(objectId: String, code: String): Set<String> =
        jdbc.sql("SELECT COALESCE(role, user_id) FROM notifications WHERE object_id = :o AND code = :c")
            .param("o", objectId).param("c", code).query(String::class.java).list().toSet()

    private fun alert(id: String, priority: String, status: String, extra: String = "") =
        """{"id":"$id","type":"VELOCITY","priority":"$priority","status":"$status","payment_id":"pay_secret_1","amount":"950.00",
            "currency":"ILS","created_at":"${TestClock.now}"$extra}"""

    private fun exception(id: String, type: String, status: String = "OPEN") =
        """{"id":"$id","type":"$type","payment_id":"pay_secret_2","status":"$status","raised_at":"${TestClock.now}","amount":"10.00","currency":"ILS"}"""

    @Test
    fun `NT-01 a new fraud alert tells FRA by priority, and each escalation the party the risk engine names`() {
        poll(
            alerts =
            listOf(
                alert("fa_nt01a", "P1", "NEW"),
                alert("fa_nt01b", "P2", "ESCALATED", ""","escalated_to":"FRM","escalated_at":"${TestClock.now}""""),
                alert("fa_nt01c", "P1", "ESCALATED", ""","escalated_to":"HEAD_OF_RISK","escalated_at":"${TestClock.now}""""),
            ).joinToString(","),
        )
        val fra = signIn("u_fra_nt01", "FRA")
        val p1 = mine(fra, "fa_nt01a").single()
        assertEquals("fraud_alert.new", p1["code"])
        assertEquals("CRITICAL", p1["severity"])
        assertEquals("/fraud", p1["link"])
        assertFalse(p1.toString().contains("pay_secret") || p1.toString().contains("950"), "IDs of the alert only")
        assertEquals("fraud_alert.escalated", mine(signIn("u_frm_nt01", "FRM"), "fa_nt01b").single()["code"])
        assertEquals(setOf("HEAD_OF_RISK"), recipients("fa_nt01c", "fraud_alert.escalated"))
        assertTrue(mine(fra, "fa_nt01b").isEmpty(), "an escalated alert is not new")

        poll(alerts = alert("fa_nt01a", "P1", "IN_REVIEW"))
        assertEquals("RESOLVED", mine(signIn("u_fra_nt01", "FRA"), "fa_nt01a").single()["state"], "someone took it in the risk engine")
    }

    @Test
    fun `NT-03 an EX-01 nobody acknowledges goes to SUP after 5 minutes, then to iBURAQ operations`() {
        poll(exceptions = exception("exc_nt03a", "EX-01"))
        val raised = mine(signIn("u_ops_nt03a", "OPS"), "exc_nt03a").single()
        assertEquals("exception.raised", raised["code"])
        assertEquals("CRITICAL", raised["severity"])
        assertEquals("/exceptions?type=EX-01", raised["link"])
        assertEquals(TestClock.now.plus(Duration.ofMinutes(5)).toString(), raised["ack_due_at"])
        cell.escalate()
        assertEquals(emptySet<String>(), recipients("exc_nt03a", "exception.escalated"), "not yet due")

        TestClock.advance(Duration.ofMinutes(6))
        cell.escalate()
        val sup = mine(signIn("u_sup_nt03a", "SUP"), "exc_nt03a").single()
        assertEquals("exception.escalated", sup["code"])
        assertEquals(1, (sup["step"] as Number).toInt())
        assertEquals("CRITICAL", sup["severity"])

        TestClock.advance(Duration.ofMinutes(6))
        cell.escalate()
        cell.escalate()
        assertEquals(setOf("SUP", "IBURAQ_OPERATIONS"), recipients("exc_nt03a", "exception.escalated"))
    }

    @Test
    fun `NT-03 an acknowledgement stops the escalation, and work that started resolves it`() {
        poll(exceptions = exception("exc_nt03b", "EX-04") + "," + exception("exc_nt03c", "EX-07"))
        val ops = signIn("u_ops_nt03b", "OPS")
        val n = mine(ops, "exc_nt03b").single()
        assertEquals("HIGH", n["severity"])
        ops.post("/api/notifications/${n["id"]}/acknowledge").andExpect { status { isOk() } }

        poll(exceptions = exception("exc_nt03c", "EX-07", status = "IN_PROGRESS"))
        assertEquals("RESOLVED", mine(signIn("u_ops_nt03b", "OPS"), "exc_nt03c").single()["state"])

        TestClock.advance(Duration.ofHours(2))
        cell.escalate()
        assertEquals(emptySet<String>(), recipients("exc_nt03b", "exception.escalated"))
        assertEquals(emptySet<String>(), recipients("exc_nt03c", "exception.escalated"))
    }

    @Test
    fun `IN-08 NT-03 a service Down tells ENG and the engineer on call, then the CIO, but nothing inside a maintenance window`() {
        jdbc.sql(
            """
            INSERT INTO maintenance_windows (tenant_id, id, service, starts_at, ends_at, action_id, created_at)
            VALUES ('sbka', 'mw_nt', 'connector', :s, :e, 'act_mw_nt', :s)
            """.trimIndent(),
        ).param("s", Timestamp.from(TestClock.now.minusSeconds(60))).param("e", Timestamp.from(TestClock.now.plusSeconds(3600))).update()
        val since = TestClock.now.minusSeconds(30)
        poll(
            status =
            """{"service":"iburaq","state":"DOWN","since":"$since","state_reason":"NO_HEARTBEAT"},
                   {"service":"connector","state":"DOWN","since":"$since"},{"service":"idplus","state":"DEGRADED","since":"$since"}""",
        )
        val eng = signIn("u_eng_in08", "ENG")
        val down = mine(eng, "iburaq").single()
        assertEquals("integration.down", down["code"])
        assertEquals("CRITICAL", down["severity"])
        assertEquals("/integrations", down["link"])
        assertEquals(setOf("ENG", "ENG_ON_CALL"), recipients("iburaq", "integration.down"))
        assertEquals(emptySet<String>(), recipients("connector", "integration.down"), "inside its window")
        assertEquals(emptySet<String>(), recipients("idplus", "integration.down"))

        TestClock.advance(Duration.ofMinutes(6))
        cell.escalate()
        assertEquals(setOf("CIO"), recipients("iburaq", "integration.escalated"))

        poll(status = """{"service":"iburaq","state":"OPERATIONAL"}""")
        assertEquals("RESOLVED", mine(signIn("u_eng_in08", "ENG"), "iburaq").single()["state"])
    }

    @Test
    fun `NT-01 when the cell does not answer, nothing is resolved or invented`() {
        poll(exceptions = exception("exc_nt01z", "EX-08"))
        gateway.answer("/fraud/alerts", 503, """{"code":"UNAVAILABLE"}""")
        gateway.answer("/exceptions", 503, """{"code":"UNAVAILABLE"}""")
        gateway.answer("/integrations/status", 503, """{"code":"UNAVAILABLE"}""")
        cell.poll()
        assertEquals("OPEN", mine(signIn("u_ops_nt01z", "OPS"), "exc_nt01z").single()["state"])
    }
}
