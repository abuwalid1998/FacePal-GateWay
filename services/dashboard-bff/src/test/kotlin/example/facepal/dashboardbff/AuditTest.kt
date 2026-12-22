package example.facepal.dashboardbff

import example.facepal.dashboardbff.audit.AuditEntry
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.OidcClient
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.web.servlet.get
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.CompletableFuture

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
    fun `AD-05 a person's entry has the address the edge saw, and nothing the client wrote in the header`() {
        val aud = signIn("u_aud_ip", "AUD")
        mvc.get("/api/audit/verify") {
            cookie(aud.cookie)
            header("X-Forwarded-For", "10.9.9.9, 203.0.113.7")
        }.andExpect { status { isOk() } }
        aud.get("/api/audit")
        val mine = audit.recent("sbka", 20).filter { it.userId == "u_aud_ip" }
        assertEquals("127.0.0.1", mine.first().clientIp, "without the edge, the peer itself")
        mvc.get("/api/audit") {
            cookie(aud.cookie)
            header("X-Forwarded-For", "10.9.9.9, 203.0.113.7")
        }.andExpect { status { isOk() } }
        assertEquals("203.0.113.7", audit.recent("sbka", 5).first { it.userId == "u_aud_ip" }.clientIp)
        assertTrue(audit.recent("sbka", 500).filter { it.userId == "system" }.all { it.clientIp == null })
        // MockMvc leaves its request on this thread; the schedules run on their own.
        val outside = CompletableFuture.supplyAsync { audit.append("t_ip", "u1", listOf("ADM"), "test", "x", "OK").clientIp }.get()
        assertNull(outside, "no request, no address")
    }

    @Test
    fun `AD-05 what a change set is in the entry, only what differs, and under the chain`() {
        val change = Change(
            mapOf("name" to "Bank A", "days" to listOf("SUN")),
            mapOf(
                "name" to "Bank B",
                "days" to listOf("SUN"),
                "x" to null,
            ),
        )
        assertEquals("""{"before":{"name":"Bank A"},"after":{"name":"Bank B"}}""", change.json())
        assertNull(Change(mapOf("a" to 1), mapOf("a" to 1)).json())
        val long = Change(null, mapOf("list" to List(2000) { "entry_$it" })).json()!!
        assertTrue(long.length < Change.MAX && "\"sha256\"" in long && "\"changed\":[\"list\"]" in long, long)

        audit.append("t_change", "u1", listOf("ADM"), "act", "obj", "OK", change = change)
        audit.append("t_change", "u1", listOf("ADM"), "act", "obj", "OK")
        assertTrue(audit.verify("t_change").ok)
        jdbc.sql("ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_change").update()
        try {
            jdbc.sql(
                "UPDATE audit_log SET change_values = replace(change_values, 'Bank A', 'Bank Z') WHERE tenant_id = 't_change'",
            ).update()
        } finally {
            jdbc.sql("ALTER TABLE audit_log ENABLE TRIGGER audit_log_no_change").update()
        }
        assertEquals(1L, audit.verify("t_change").brokenAt)
    }

    @Test
    fun `AD-05 entries from before the address and the values keep their hash, and the chain goes on`() {
        val at = Instant.parse("2026-11-01T08:00:00Z")
        val old = AuditEntry(1, "aud_old", at, "u1", "OPS", "login", "dashboard", "OK", false, null, AuditLog.GENESIS, "", v = 1)
        // SHA-256 over the length-prefixed fields as the first version of the log wrote them.
        val fields = listOf(AuditLog.GENESIS, "t_old", "1", "aud_old", "$at", "u1", "OPS", "login", "dashboard", "OK", "false", "")
        val hash = OidcClient.sha256(fields.joinToString("") { "${it.length}:$it" })
        assertEquals(hash, AuditLog.hashOf("t_old", old))
        jdbc.sql(
            """
            INSERT INTO audit_log (tenant_id, position, id, at, user_id, roles, event, object, outcome, unmasked, prev_hash, hash)
            VALUES ('t_old', 1, 'aud_old', :at, 'u1', 'OPS', 'login', 'dashboard', 'OK', false, :p, :h)
            """.trimIndent(),
        ).param("at", Timestamp.from(at)).param("p", AuditLog.GENESIS).param("h", hash).update()
        jdbc.sql("INSERT INTO audit_head (tenant_id, position, hash) VALUES ('t_old', 1, :h)").param("h", hash).update()
        audit.append("t_old", "u1", listOf("OPS"), "logout", "dashboard", "OK")
        assertEquals(2L, audit.verify("t_old").also { assertTrue(it.ok) }.entries)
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
    fun `BR-10 users over the number of unmasked views are found`() {
        val since = Instant.now().minusSeconds(3600 * 24 * 365)
        audit.append("t_br10", "u1", listOf("OPS"), "view", "payment:pay_1", "OK", unmasked = true)
        audit.append("t_br10", "u1", listOf("CSA"), "view", "payment:pay_2", "OK", unmasked = false)
        audit.append("t_br10", "u1", listOf("OPS"), "view", "payment:pay_3", "OK", unmasked = true)
        audit.append("t_br10", "u2", listOf("OPS"), "view", "payment:pay_1", "OK", unmasked = true)
        assertEquals(listOf("u1"), audit.unmaskedViewers("t_br10", since, 1))
        assertEquals(emptyList<String>(), audit.unmaskedViewers("t_br10", since, 2))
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
                "v", "client_ip", "change_values",
            ),
            columns.toSet(),
        )
    }
}
