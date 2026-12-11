package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.DriverManager
import java.sql.SQLException
import javax.sql.DataSource

/**
 * AD-05 and ADR-0031: the login the running BFF gets from Vault (`IN ROLE dashboard_bff_app`)
 * can add to the audit log but never change, delete or empty it, nor switch its trigger off.
 */
class AppRoleTest : BffTest() {
    @Autowired lateinit var jdbc: JdbcClient

    @Autowired lateinit var dataSource: DataSource

    private fun runtimeLogin(): java.sql.Connection {
        val name = "bff_runtime_" + System.nanoTime()
        jdbc.sql("CREATE ROLE $name LOGIN IN ROLE dashboard_bff_app").update()
        val url = dataSource.connection.use { it.metaData.url }
        return DriverManager.getConnection(url, name, "")
    }

    private fun refused(c: java.sql.Connection, sql: String) {
        val e = assertThrows<SQLException>(sql) { c.createStatement().use { it.execute(sql) } }
        // 42501 insufficient_privilege: refused by the database, before the trigger (P0001) is even reached.
        assertEquals("42501", e.sqlState, "$sql: ${e.message}")
    }

    @Test
    fun `AD-05 the runtime login appends to the audit log and can do nothing else to it`() {
        runtimeLogin().use { c ->
            c.createStatement().use {
                it.execute(
                    """
                    INSERT INTO audit_log (tenant_id, position, id, at, user_id, roles, event, object, outcome, unmasked, prev_hash, hash)
                    VALUES ('role-test', 1, 'aud_role_test', now(), 'u', '', 'login', 'dashboard', 'OK', false, '0', '1')
                    """.trimIndent(),
                )
            }
            refused(c, "UPDATE audit_log SET outcome = 'EDITED' WHERE tenant_id = 'role-test'")
            refused(c, "DELETE FROM audit_log WHERE tenant_id = 'role-test'")
            refused(c, "TRUNCATE audit_log")
            refused(c, "ALTER TABLE audit_log DISABLE TRIGGER audit_log_no_change")
            refused(c, "DROP TRIGGER audit_log_no_change ON audit_log")
            refused(c, "DROP TABLE audit_log")
            // Its own work goes on as before.
            c.createStatement().use { it.execute("UPDATE actions SET updated_at = updated_at WHERE id = 'none'") }
            c.createStatement().use { it.execute("DELETE FROM report_runs WHERE id = 'none'") }
        }
    }

    @Test
    fun `AD-05 every table has its grant to the runtime role`() {
        val missing =
            jdbc.sql(
                """
                SELECT c.relname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                WHERE n.nspname = 'public' AND c.relkind = 'r' AND c.relname <> 'flyway_schema_history'
                  AND NOT has_table_privilege('dashboard_bff_app', c.oid, 'SELECT')
                """.trimIndent(),
            ).query(String::class.java).list()
        assertTrue(missing.isEmpty(), "tables without a grant to dashboard_bff_app: $missing")
    }
}
