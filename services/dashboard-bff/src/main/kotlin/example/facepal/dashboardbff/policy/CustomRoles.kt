package example.facepal.dashboardbff.policy

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.auth.Session
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * The bank's cloned roles (AD-03), handed to the policy with every decision. The policy checks
 * each grant against the role family again, so a row edited by hand cannot widen access.
 */
@Component
class CustomRoles(private val jdbc: JdbcClient) {
    fun forTenant(tenant: String): Map<String, Map<String, Any?>> =
        jdbc.sql("SELECT name, base, grants FROM custom_roles WHERE tenant_id = :t")
            .param("t", tenant)
            .query { rs, _ -> rs.getString(1) to mapOf("base" to rs.getString(2), "grants" to JSONObjectUtils.parse(rs.getString(3))) }
            .list()
            .toMap()

    /** The session's user as the policy sees them, with only the custom roles they hold. */
    fun user(s: Session): PolicyUser {
        val custom = if (s.roles.all { it in STANDARD }) emptyMap() else forTenant(s.tenant).filterKeys { it in s.roles }
        return PolicyUser(s.userId, s.roles, s.elevated, custom)
    }

    /** The standard role [role] derives from: itself for a standard role, else its clone's base. */
    fun baseOf(tenant: String, role: String): String = if (role in STANDARD) {
        role
    } else {
        jdbc.sql("SELECT base FROM custom_roles WHERE tenant_id = :t AND name = :n")
            .param("t", tenant)
            .param("n", role)
            .query(String::class.java)
            .optional()
            .orElseThrow { IllegalStateException("role without a base") }
    }

    companion object {
        val STANDARD = setOf("ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE")
    }
}
