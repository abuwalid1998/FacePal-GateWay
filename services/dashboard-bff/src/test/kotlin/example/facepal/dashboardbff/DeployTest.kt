package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.web.SecurityHeaders
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import java.sql.DriverManager

/** NF-12 and ADR-0032: the pages, their headers, and the migration job. */
class DeployTest : BffTest() {
    @Test
    fun `NF-12 every answer carries the security headers, a strict CSP without inline code first`() {
        val csp = SecurityHeaders.HEADERS.getValue("Content-Security-Policy")
        assertTrue("script-src 'self';" in csp && "'unsafe-inline'" !in csp && "'unsafe-eval'" !in csp, csp)
        assertTrue("frame-ancestors 'none'" in csp && "default-src 'none'" in csp)
        listOf("/", "/api/me", "/assets/app-1a2b.js", "/actuator/health").forEach { path ->
            val r = mvc.get(path).andReturn().response
            SecurityHeaders.HEADERS.forEach { (k, v) -> assertEquals(v, r.getHeader(k), "$k on $path") }
        }
    }

    @Test
    fun `ASVS 8_2_1 no API answer may be kept by the browser, signed in or not, found or not`() {
        listOf("/api/me", "/api/payments", "/api/customers/fp_w4", "/api/no-such-thing").forEach { path ->
            val r = mvc.get(path).andReturn().response
            assertEquals("no-store", r.getHeader("Cache-Control"), "Cache-Control on $path (${r.status})")
        }
    }

    @Test
    fun `NF-12 the dashboard is served from the BFF's origin, every page path answers index html`() {
        listOf("/", "/overview", "/transactions/pay_01JHX4C2Q8", "/reports/runs/rpr_1").forEach { path ->
            mvc.get(path).andExpect {
                status { isOk() }
                content { contentTypeCompatibleWith("text/html") }
                header { string("Cache-Control", "no-cache") }
                content { string(org.hamcrest.Matchers.containsString("<div id=\"root\">")) }
            }
        }
        mvc.get("/assets/app-1a2b.js").andExpect {
            status { isOk() }
            header { string("Cache-Control", org.hamcrest.Matchers.containsString("immutable")) }
        }
        // The BFF's own paths never fall back to the page.
        mvc.get("/api/nothing-here").andExpect { status { isUnauthorized() } }
        mvc.get("/auth/nothing").andExpect { status { isNotFound() } }
        mvc.get("/assets/missing.js").andExpect { status { isNotFound() } }
        mvc.get("/assets/../index.html").andExpect { status { is4xxClientError() } }
    }

    @Test
    fun `AD-05 the migration job applies every migration with the bank's app role and nothing else`() {
        val url = LocalPostgres.jdbcUrl("dashboard_bff_migrate_test")
        assertEquals(10, Migrate.run(url, "facepal", "", "dashboard_bff_mt_app"))
        assertEquals(0, Migrate.run(url, "facepal", "", "dashboard_bff_mt_app"), "a second run changes nothing")
        DriverManager.getConnection(url, "facepal", "").use { c ->
            val rs = c.createStatement().executeQuery(
                "SELECT has_table_privilege('dashboard_bff_mt_app', 'audit_log', 'INSERT'), " +
                    "has_table_privilege('dashboard_bff_mt_app', 'audit_log', 'UPDATE'), " +
                    "has_table_privilege('dashboard_bff_mt_app', 'actions', 'UPDATE'), " +
                    "has_table_privilege('dashboard_bff_mt_app', 'bank_settings', 'UPDATE')",
            )
            rs.next()
            assertEquals(listOf(true, false, true, false), listOf(rs.getBoolean(1), rs.getBoolean(2), rs.getBoolean(3), rs.getBoolean(4)))
        }
        assertThrows(IllegalArgumentException::class.java) { Migrate.run(url, "facepal", "", "x; DROP TABLE audit_log") }
    }
}
