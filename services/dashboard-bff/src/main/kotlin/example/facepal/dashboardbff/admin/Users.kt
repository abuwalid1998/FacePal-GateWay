package example.facepal.dashboardbff.admin

import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock

/**
 * The bank's users (AD-02, ADR-0045): who they are, which roles they hold and where each comes
 * from, and `disable_user` and `enable_user`, which an administrator proposes and a second one
 * approves. A role is "directory" when the bank's identity provider maps it at every sign-in (a
 * direct realm-role mapping) and "dashboard" when the dashboard granted it (a `dashboard-<role>`
 * group, ADR-0031). Users appear at their first sign-in through the bank's identity provider:
 * the dashboard creates no local accounts (AD-01). Nothing but username, name, state, creation
 * time and roles leaves this class; nothing about a user is logged.
 */
@Component
class Users(
    private val keycloak: KeycloakAdmin,
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.DISABLE_USER, Catalog.ENABLE_USER)

    /** AD-02: a page of users, 50 at a time, with the user actions the reader's roles may propose. */
    fun list(s: Session, q: String?, cursor: String?): Map<String, Any?> {
        val user = customRoles.user(s)
        val d = policy.view(user, VIEW)
        if (!d.allow) throw refused(d)
        val search = q?.trim()?.takeIf { it.isNotEmpty() }
        if (search != null &&
            !SEARCH.matches(search)
        ) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "q is 1 to 64 characters")
        }
        val first = cursor?.toIntOrNull()?.takeIf { it in 0..100_000 } ?: 0
        val known = CustomRoles.STANDARD + customRoles.forTenant(s.tenant).keys
        val items =
            try {
                keycloak.users(first, PAGE, search).map { u ->
                    val directory = keycloak.realmRoles(u.id).orEmpty().filter { it in known }.map { it to "directory" }
                    val granted = keycloak.groups(u.id).orEmpty().mapNotNull(UserRoles::role).filter {
                        it in known
                    }.map { it to "dashboard" }
                    linkedMapOf(
                        "id" to u.id,
                        "username" to u.username,
                        "name" to u.name,
                        "enabled" to u.enabled,
                        "created_at" to u.createdAt?.toString(),
                        "roles" to (directory + granted).distinct().sortedWith(compareBy({ it.first }, { it.second }))
                            .map { (role, source) -> mapOf("role" to role, "source" to source) },
                        "self" to (u.id == s.userId),
                    ).filterValues { it != null }
                }
            } catch (e: KeycloakUnavailable) {
                throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "KEYCLOAK_UNAVAILABLE", "the bank's sign-on did not answer")
            }
        return mapOf(
            "items" to items,
            "next_cursor" to if (items.size == PAGE) (first + PAGE).toString() else null,
            "allowed_actions" to USER_ACTIONS.filter { policy.act(user, it).allow },
        ).filterValues { it != null }
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (!USER_ID.matches(target)) throw bad("INVALID_TARGET", "target must be the user's ID")
        if (reason.isBlank() || reason.length > 500) throw bad("REASON_REQUIRED", "give a reason of up to 500 characters")
        params.keys.firstOrNull()?.let { throw bad("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
    }

    /** Disabling also ends the user's sessions, in Keycloak and here, so it holds at once. */
    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val enable = action == Catalog.ENABLE_USER
        return try {
            if (!keycloak.setEnabled(target, enable)) return GatewayResult(404, "USER_NOT_FOUND")
            if (!enable) {
                keycloak.logout(target)
                val ended =
                    jdbc.sql(
                        "UPDATE sessions SET ended_at = :now, end_reason = 'USER_DISABLED' WHERE tenant_id = :t AND user_id = :u AND ended_at IS NULL",
                    ).param("now", Timestamp.from(clock.instant()))
                        .param("t", tenant)
                        .param("u", target)
                        .update()
                if (ended > 0) audit.append(tenant, "system", emptyList(), "session.ended", "$target:$actionId", "USER_DISABLED")
            }
            audit.append(
                tenant,
                "system",
                emptyList(),
                if (enable) "user.enabled" else "user.disabled",
                "$target:$actionId",
                if (enable) "ENABLED" else "DISABLED",
                change = Change(mapOf("enabled" to !enable), mapOf("enabled" to enable)),
            )
            GatewayResult(204, null)
        } catch (e: KeycloakUnavailable) {
            GatewayResult(null, "KEYCLOAK_UNAVAILABLE")
        }
    }

    private fun bad(code: String, detail: String) = ApiProblem(HttpStatus.BAD_REQUEST, code, detail)

    companion object {
        const val VIEW = "admin.users_roles"
        private const val PAGE = 50
        private val USER_ACTIONS = listOf(Catalog.CHANGE_USER_ROLES, Catalog.DISABLE_USER, Catalog.ENABLE_USER)
        private val USER_ID = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        private val SEARCH = Regex("^[\\p{L}\\p{N} ._@-]{1,64}$")
    }
}
