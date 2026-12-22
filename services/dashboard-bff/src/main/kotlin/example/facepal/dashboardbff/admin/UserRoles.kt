package example.facepal.dashboardbff.admin

import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock

/**
 * `change_user_roles` (AD-02, ADR-0031): an administrator proposes, a second administrator
 * approves, and only then does the BFF change the user's `dashboard-<role>` group memberships in
 * the bank's Keycloak realm. Until then nothing changes anywhere: an unapproved role change has
 * no effect. Roles that come from the bank's own directory (the identity provider's groups) are
 * changed at the bank; the dashboard grants and takes back only what it granted.
 *
 * Parameters: `grant` and `revoke`, each a list of role names (standard or the bank's cloned
 * roles), at least one role in all, none in both. The target is the user's Keycloak ID.
 */
@Component
class UserRoles(
    private val keycloak: KeycloakAdmin,
    private val customRoles: CustomRoles,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.CHANGE_USER_ROLES)

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) =
        check(s, target, params, reason)

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>) =
        execute(tenant, actionId, target, params)

    /** Refuses a malformed or forbidden proposal before it is stored. */
    fun check(s: Session, target: String, params: Map<String, Any?>, reason: String) {
        if (!USER_ID.matches(target)) throw bad("INVALID_TARGET", "target must be the user's ID")
        if (target == s.userId) throw ApiProblem(HttpStatus.FORBIDDEN, "SELF_ROLE_CHANGE", "nobody changes their own roles")
        if (reason.isBlank() || reason.length > 500) throw bad("REASON_REQUIRED", "give a reason of up to 500 characters")
        params.keys.firstOrNull { it !in setOf("grant", "revoke") }?.let { throw bad("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        val known = CustomRoles.STANDARD + customRoles.forTenant(s.tenant).keys
        val grant = roles(params, "grant", known)
        val revoke = roles(params, "revoke", known)
        if (grant.isEmpty() && revoke.isEmpty()) throw bad("MISSING_PARAMETER:grant", "grant or revoke at least one role")
        if (grant.intersect(revoke).isNotEmpty()) throw bad("INVALID_PARAMETER:revoke", "a role cannot be granted and revoked at once")
    }

    /**
     * Runs an approved change. Group joins and leaves are idempotent, so a retry after Keycloak
     * timed out changes nothing twice. The user's sessions end, here and in Keycloak, so the new
     * roles apply from their next sign-in.
     */
    fun execute(tenant: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val grant = names(params["grant"])
        val revoke = names(params["revoke"])
        return try {
            val before = keycloak.groups(target) ?: return GatewayResult(404, "USER_NOT_FOUND")
            val ids = (grant + revoke).associateWith { keycloak.groupId(group(it)) }
            ids.entries.firstOrNull { it.value == null }?.let { return GatewayResult(422, "ROLE_GROUP_MISSING:${it.key}") }
            grant.forEach { keycloak.join(target, ids.getValue(it)!!) }
            revoke.forEach { keycloak.leave(target, ids.getValue(it)!!) }
            keycloak.logout(target)
            val ended =
                jdbc.sql(
                    "UPDATE sessions SET ended_at = :now, end_reason = 'ROLES_CHANGED' WHERE tenant_id = :t AND user_id = :u AND ended_at IS NULL",
                ).param("now", Timestamp.from(clock.instant()))
                    .param("t", tenant)
                    .param("u", target)
                    .update()
            val was = before.mapNotNull(::role).sorted()
            val now = (was + grant.map { it.uppercase() } - revoke.map { it.uppercase() }.toSet()).distinct().sorted()
            // AD-05: before and after, by role name; the reader finds who asked and who approved under actionId.
            audit.append(
                tenant,
                "system",
                emptyList(),
                "user.roles",
                "$target:${was.joinToString(",")}>${now.joinToString(",")}",
                "CHANGED",
                change = Change(mapOf("roles" to was), mapOf("roles" to now)),
            )
            if (ended > 0) audit.append(tenant, "system", emptyList(), "session.ended", "$target:$actionId", "ROLES_CHANGED")
            GatewayResult(204, null)
        } catch (e: KeycloakUnavailable) {
            GatewayResult(null, "KEYCLOAK_UNAVAILABLE")
        }
    }

    private fun roles(params: Map<String, Any?>, key: String, known: Set<String>): List<String> {
        val v = params[key] ?: return emptyList()
        val list = v as? List<*> ?: throw bad("INVALID_PARAMETER:$key", "a list of role names")
        if (list.size > MAX_ROLES ||
            list.any { it !is String || !NAME.matches(it) }
        ) {
            throw bad("INVALID_PARAMETER:$key", "a list of role names")
        }
        list.firstOrNull { it !in known }?.let { throw bad("UNKNOWN_ROLE:$it", "no such role") }
        return list.map { it as String }.distinct()
    }

    private fun bad(code: String, detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, detail)

    companion object {
        const val MAX_ROLES = 20
        private val USER_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val NAME = Regex("^[A-Za-z0-9_-]{2,40}$")

        /** The realm group that carries [role]: `dashboard-ops` for OPS. */
        fun group(role: String) = "dashboard-" + role.lowercase()

        fun role(group: String): String? = group.takeIf { it.startsWith("dashboard-") }?.removePrefix("dashboard-")?.uppercase()

        private fun names(v: Any?): List<String> = (v as? List<*>).orEmpty().filterIsInstance<String>().distinct()
    }
}
