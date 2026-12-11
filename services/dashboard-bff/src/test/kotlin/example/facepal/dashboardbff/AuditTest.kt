package example.facepal.dashboardbff

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant

/** BRD 'Audit': append only, hash chained, verifiable; BR-10 counts unmasked views. */
class AuditTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    @Autowired lateinit var jdbc: JdbcClient

    @Test
    fun `sign-ins and actions are audited and the chain verifies`() {
        val ops = signIn("u_ops_aud", "OPS")
        ops.post("/api/actions", """{"action":"send_inquiry","target":"pay_a1","reason":"audit me"}""")
        val adm = signIn("u_adm_aud", "ADM")
        adm.get("/api/audit/verify").andExpect {
            status { isOk() }
            jsonPath("$.ok") { value(true) }
        }
        val events = audit.recent("sbka", 500).map { it.event to it.userId }
        assertTrue(("login" to "u_ops_aud") in events)
        assertTrue(("action.proposed" to "u_ops_aud") in events)
        assertTrue(("action.executed" to "system") in events)
    }

    @Test
    fun `only roles with the audit log may verify it`() {
        signIn("u_ops_noaud", "OPS").get("/api/audit/verify").andExpect { status { isForbidden() } }
        signIn("u_aud_ok", "AUD").get("/api/audit/verify").andExpect { status { isOk() } }
    }

    @Test
    fun `the database refuses to change or delete an audit entry`() {
        audit.append("t_trigger", "u1", listOf("ADM"), "test", "x", "OK")
        val update = assertThrows(Exception::class.java) {
            jdbc.sql("UPDATE audit_log SET outcome = 'EDITED' WHERE tenant_id = 't_trigger'").update()
        }
        assertTrue("append only" in (update.cause?.message ?: update.message ?: ""), update.toString())
        assertThrows(Exception::class.java) { jdbc.sql("DELETE FROM audit_log WHERE tenant_id = 't_trigger'").update() }
        assertThrows(Exception::class.java) { jdbc.sql("TRUNCATE audit_log").update() }
    }

    @Test
    fun `an edit made with the trigger switched off breaks the chain at that entry`() {
        repeat(5) { audit.append("t_tamper", "u$it", listOf("OPS"), "act", "obj$it", "OK") }
        assertTrue(audit.verify("t_tamper").ok)
        jdbc.sql("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_change").update()
        try {
            jdbc.sql("UPDATE audit_log SET outcome = 'DENIED' WHERE tenant_id = 't_tamper' AND position = 3").update()
        } finally {
            jdbc.sql("ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_change").update()
        }
        val check = audit.verify("t_tamper")
        assertFalse(check.ok)
        assertEquals(3L, check.brokenAt)
    }

    @Test
    fun `a deleted tail is noticed through the chain head`() {
        repeat(3) { audit.append("t_tail", "u$it", listOf("OPS"), "act", "obj$it", "OK") }
        jdbc.sql("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_change").update()
        try {
            jdbc.sql("DELETE FROM audit_log WHERE tenant_id = 't_tail' AND position = 3").update()
        } finally {
            jdbc.sql("ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_change").update()
        }
        assertEquals(3L, audit.verify("t_tail").brokenAt)
    }

    @Test
    fun `BR-10 unmasked views are counted`() {
        val since = Instant.now().minusSeconds(3600 * 24 * 365)
        audit.append("t_br10", "u1", listOf("OPS"), "view", "payment:pay_1", "OK", unmasked = true)
        audit.append("t_br10", "u1", listOf("CSA"), "view", "payment:pay_2", "OK", unmasked = false)
        assertEquals(1L, audit.unmaskedViews("t_br10", since))
    }

    @Test
    fun `audit entries hold IDs and codes, never customer data`() {
        val columns = jdbc.sql(
            "SELECT column_name FROM information_schema.columns WHERE table_name = 'audit_log'",
        ).query(String::class.java).list()
        assertEquals(
            setOf(
                "tenant_id", "position", "id", "at", "user_id", "roles", "event", "object", "outcome",
                "unmasked", "trace_id", "prev_hash", "hash",
            ),
            columns.toSet(),
        )
    }
}
