package example.facepal.dashboardbff.admin

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.policy.PolicyUser
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock

/**
 * Roles (AD-03, ADR-0045): the BRD matrix for every standard role with what each family may never
 * hold, the bank's clones, and `change_custom_role`, which defines, changes or removes a clone once
 * a second administrator approves. The policy's `define_role` checks a clone when it is proposed and
 * again when it is stored; the policy checks its grants again on every decision as well.
 *
 * A clone is a definition: whoever holds it is decided in the bank's sign-on, through the realm
 * group `dashboard-<name>` (ADR-0031), which the page says is missing until the bank creates it.
 * Parameters: `base` and `grants` (permission to level), or `remove: true`. The target is the name.
 */
@Component
class Roles(
    private val keycloak: KeycloakAdmin,
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.CHANGE_CUSTOM_ROLE)

    @Suppress("UNCHECKED_CAST")
    fun read(s: Session): Map<String, Any?> {
        val user = customRoles.user(s)
        val d = policy.decide(user, mapOf("kind" to "matrix"))
        if (!d.allow) throw refused(d)
        val matrix = d.fields["matrix"] as? Map<String, Map<String, Any?>> ?: emptyMap()
        val forbidden = d.fields["forbidden"] as? Map<String, List<String>> ?: emptyMap()
        val standard = (d.fields["roles"] as? List<String>).orEmpty().map { role ->
            mapOf(
                "name" to role,
                "grants" to matrix.entries.mapNotNull { (perm, levels) -> (levels[role] as? String)?.let { perm to it } }.toMap(),
                "forbidden" to forbidden[role].orEmpty(),
            )
        }
        val custom =
            jdbc.sql("SELECT name, base, grants, created_at FROM custom_roles WHERE tenant_id = :t ORDER BY name")
                .param("t", s.tenant)
                .query { rs, _ ->
                    linkedMapOf<String, Any?>(
                        "name" to rs.getString(1),
                        "base" to rs.getString(2),
                        "grants" to JSONObjectUtils.parse(rs.getString(3)),
                        "created_at" to rs.getTimestamp(4).toInstant().toString(),
                    )
                }.list()
        val inSignOn = try {
            custom.associate { it["name"] to (keycloak.groupId(UserRoles.group(it["name"] as String)) != null) }
        } catch (e: KeycloakUnavailable) {
            emptyMap()
        }
        custom.forEach { c -> inSignOn[c["name"]]?.let { c["in_sign_on"] = it } }
        return mapOf(
            "standard" to standard,
            "permissions" to matrix.keys.sorted(),
            "custom" to custom,
            "allowed_actions" to listOf(Catalog.CHANGE_CUSTOM_ROLE).filter { policy.act(user, it).allow },
        )
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (!NAME.matches(target)) throw bad("INVALID_TARGET", "target is the role's name: capitals, digits and hyphens")
        if (reason.isBlank() || reason.length > 500) throw bad("REASON_REQUIRED", "give a reason of up to 500 characters")
        if (params["remove"] != null) {
            if (params["remove"] != true) throw bad("INVALID_PARAMETER:remove", "remove is true or left out")
            params.keys.firstOrNull { it != "remove" }?.let { throw bad("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
            if (target !in customRoles.forTenant(s.tenant)) throw bad("UNKNOWN_ROLE:$target", "no such role")
            return
        }
        params.keys.firstOrNull { it !in setOf("base", "grants") }?.let { throw bad("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        val base = params["base"] as? String ?: throw bad("MISSING_PARAMETER:base", "the standard role it is cloned from")
        val grants = params["grants"] as? Map<*, *> ?: throw bad("MISSING_PARAMETER:grants", "permission to level")
        if (grants.size > MAX_GRANTS || grants.any { (k, v) -> k !is String || v !is String }) {
            throw bad("INVALID_PARAMETER:grants", "permission to level")
        }
        val refused = problems(customRoles.user(s), target, base, grants)
        if (refused != null) throw bad(refused, "the role's family may not hold this")
    }

    private fun stored(tenant: String, name: String): Map<String, Any?>? =
        jdbc.sql("SELECT base, grants FROM custom_roles WHERE tenant_id = :t AND name = :n").param("t", tenant).param("n", name)
            .query { rs, _ -> mapOf("base" to rs.getString(1), "grants" to JSONObjectUtils.parse(rs.getString(2))) }
            .optional().orElse(null)

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val before = stored(tenant, target)
        if (params["remove"] == true) {
            val gone = jdbc.sql(
                "DELETE FROM custom_roles WHERE tenant_id = :t AND name = :n",
            ).param("t", tenant).param("n", target).update()
            if (gone == 0) return GatewayResult(404, "UNKNOWN_ROLE")
            audit.append(tenant, "system", emptyList(), "role.removed", "$target:$actionId", "REMOVED", change = Change(before, null))
            return GatewayResult(204, null)
        }
        val base = params["base"] as String
        val grants = params["grants"] as Map<*, *>
        // The matrix may have changed since the proposal: the policy decides again before anything is stored.
        problems(PolicyUser("system", emptyList()), target, base, grants)?.let { return GatewayResult(422, it) }
        val now = Timestamp.from(clock.instant())
        jdbc.sql(
            """
            INSERT INTO custom_roles (tenant_id, name, base, grants, created_at) VALUES (:t, :n, :b, :g, :now)
            ON CONFLICT (tenant_id, name) DO UPDATE SET base = EXCLUDED.base, grants = EXCLUDED.grants
            """.trimIndent(),
        ).param("t", tenant)
            .param("n", target)
            .param("b", base)
            .param("g", JSONObjectUtils.toJSONString(grants.entries.associate { (k, v) -> k as String to v }))
            .param("now", now)
            .update()
        val change = Change(before, mapOf("base" to base, "grants" to grants))
        audit.append(tenant, "system", emptyList(), "role.defined", "$target:$base:$actionId", "DEFINED", change = change)
        return GatewayResult(204, null)
    }

    /** The first problem the policy finds with the clone, or null when it may be stored. */
    private fun problems(user: PolicyUser, name: String, base: String, grants: Map<*, *>): String? {
        val d = policy.decide(user, mapOf("kind" to "define_role", "role" to mapOf("name" to name, "base" to base, "grants" to grants)))
        return if (d.allow) null else d.problems.firstOrNull() ?: d.reason ?: "CUSTOM_ROLE_REFUSED"
    }

    private fun bad(code: String, detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, detail)

    companion object {
        private const val MAX_GRANTS = 64
        private val NAME = Regex("^[A-Z][A-Z0-9-]{1,39}$")
    }
}
