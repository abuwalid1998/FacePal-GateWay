package example.facepal.dashboardbff.actions

import example.facepal.dashboardbff.auth.Session

/**
 * An action the dashboard runs itself rather than through gateway-v1 (`operation: null` in the
 * policy data): role changes, users, cloned roles, bank settings and maintenance windows
 * (ADR-0031, ADR-0045). The maker-checker flow is the same as for any other action; only the
 * last step differs.
 */
interface DashboardAction {
    /** The action names this component runs. */
    val names: Set<String>

    /** Refuses a malformed or forbidden proposal before it is stored (an ApiProblem). */
    fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String)

    /** Runs an approved action. A retryable result is sent again with the same action ID. */
    fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult
}
