package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.Browser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

/** NT-01 (ADR-0046): in-app notifications for approvals and report completions, for a user or a role. */
@Suppress("UNCHECKED_CAST")
class NotificationsTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    private val recall = """{"action":"request_recall","target":"pay_nt01","params":{"reason_code":"DUPL"},"reason":"paid twice"}"""

    private fun json(b: Browser, path: String): Map<String, Any?> =
        JSONObjectUtils.parse(b.get(path).andExpect { status { isOk() } }.andReturn().response.contentAsString)

    private fun items(b: Browser, query: String = ""): List<Map<String, Any?>> =
        json(b, "/api/notifications$query")["items"] as List<Map<String, Any?>>

    private fun about(b: Browser, objectId: String, code: String) = items(b).filter { it["object_id"] == objectId && it["code"] == code }

    /** NT-01's acceptance criterion: what was asked for shows within 5 seconds, from the scheduled jobs alone. */
    private fun <T> within5s(what: String, probe: () -> T?): T {
        val until = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < until) {
            probe()?.let { return it }
            Thread.sleep(100)
        }
        throw AssertionError("not within 5 seconds: $what")
    }

    private fun propose(maker: Browser): String {
        val made = maker.post("/api/actions", recall).andExpect { status { isCreated() } }.andReturn().response.contentAsString
        return Regex("\"id\":\"(act_[^\"]+)\"").find(made)!!.groupValues[1]
    }

    @Test
    fun `NT-01 each checker role is told within 5 seconds of an action waiting, and the maker of what became of it`() {
        val maker = signIn("u_ops_nt01a", "OPS")
        val id = propose(maker)
        val sup = signIn("u_sup_nt01a", "SUP")
        val pending = within5s("SUP told") { about(sup, id, "action.pending").singleOrNull() }
        assertEquals("SUP", pending["for"])
        assertEquals("NORMAL", pending["severity"])
        assertEquals("/exceptions/approvals", pending["link"])
        assertEquals("OPEN", pending["state"])
        within5s("FRM told too") { about(signIn("u_frm_nt01a", "FRM"), id, "action.pending").singleOrNull() }
        assertTrue(about(maker, id, "action.pending").isEmpty(), "the maker is not asked to approve")
        assertTrue(about(signIn("u_csa_nt01a", "CSA"), id, "action.pending").isEmpty())

        sup.post("/api/actions/$id/return", """{"note":"attach the evidence"}""").andExpect { status { isOk() } }
        val returned = within5s("maker told") { about(maker, id, "action.returned").singleOrNull() }
        assertEquals("you", returned["for"])
        assertEquals("/exceptions/approvals", returned["link"])
        assertTrue(about(signIn("u_ops_nt01b", "OPS"), id, "action.returned").isEmpty(), "only the maker")
        val closed =
            within5s("the request to approve closes") {
                about(sup, id, "action.pending").singleOrNull()?.takeIf { it["state"] == "RESOLVED" }
            }
        assertFalse(items(sup, "?state=open").any { it["id"] == closed["id"] })
    }

    @Test
    fun `NT-01 a finished report run is announced to the user who ran it alone`() {
        gateway.answer(
            "/reports/RP-01",
            200,
            """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"UTC","generated_at":"2026-12-01T09:00:00Z",
            "columns":["date","funding_source","currency","payments","credited","failed","in_progress","success_rate","credited_value"],
            "rows":[["2026-11-30","account","ILS","5","2","2","1","0.4000","11.05"]]}""",
        )
        val user = signIn("u_ops_nt01r", "OPS")
        val run =
            user.post("/api/reports/runs", """{"report_id":"RP-01","from":"2026-11-30","to":"2026-11-30","time_zone":"UTC"}""")
                .andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val runId = JSONObjectUtils.parse(run)["id"] as String
        val ready = within5s("report ready") { about(user, runId, "report.ready").singleOrNull() }
        assertEquals("/reports/runs/$runId", ready["link"])
        assertEquals("you", ready["for"])
        assertTrue(about(signIn("u_ops_nt01s", "OPS"), runId, "report.ready").isEmpty())
    }

    @Test
    fun `NT-01 one acknowledgement counts for the whole role, takes an Idempotency-Key and is audited`() {
        val id = propose(signIn("u_ops_nt01k", "OPS"))
        val a = signIn("u_sup_nt01k", "SUP")
        val n = within5s("SUP told") { about(a, id, "action.pending").singleOrNull() }
        val before = (json(a, "/api/notifications/summary")["open"] as Number).toInt()
        assertTrue(before >= 1)

        a.post("/api/notifications/${n["id"]}/acknowledge", key = "ack-nt01k").andExpect {
            status { isOk() }
            jsonPath("$.state") { value("ACKNOWLEDGED") }
            jsonPath("$.acknowledged_by") { value("u_sup_nt01k") }
        }
        a.post("/api/notifications/${n["id"]}/acknowledge", key = "ack-nt01k").andExpect { status { isOk() } }
        assertFalse(items(a, "?state=open").any { it["id"] == n["id"] }, "no longer open")
        val seen = about(signIn("u_sup_nt01l", "SUP"), id, "action.pending").single()
        assertEquals("ACKNOWLEDGED", seen["state"])
        assertEquals("u_sup_nt01k", seen["acknowledged_by"])
        assertEquals(1, audit.recent("sbka", 50).count { it.event == "notification.acknowledged" && it.obj == n["id"] })

        val ops = signIn("u_ops_nt01m", "OPS")
        ops.post("/api/notifications/${n["id"]}/acknowledge").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOTIFICATION_NOT_FOUND") }
        }
        a.post("/api/notifications/ntf_nope/acknowledge").andExpect { status { isNotFound() } }
    }

    @Test
    fun `NT-01 notifications carry codes and IDs only, and pages are bounded`() {
        val id = propose(signIn("u_ops_nt01p", "OPS"))
        val sup = signIn("u_sup_nt01p", "SUP")
        val n = within5s("SUP told") { about(sup, id, "action.pending").singleOrNull() }
        val allowed =
            setOf("id", "code", "severity", "for", "object_id", "link", "state", "step") +
                setOf("created_at", "ack_due_at", "acknowledged_at", "acknowledged_by")
        assertTrue(allowed.containsAll(n.keys), "${n.keys}")
        assertFalse(n.toString().contains("pay_nt01"), "no payment or reason text")
        assertFalse(n.toString().contains("paid twice"))
        val page = json(sup, "/api/notifications")
        assertTrue((page["items"] as List<*>).size <= 50)
        sup.get("/api/notifications?state=nonsense").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
        sup.get("/api/notifications?cursor=abc").andExpect { jsonPath("$.code") { value("INVALID_REQUEST") } }
    }
}
