package example.facepal.dashboardbff.reports

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.admin.badRequest
import example.facepal.dashboardbff.admin.refused
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/**
 * Who may take data away in a file (BRD "Export data to file"), and BR-11 (ADR-0080): a file above
 * the bank's row limit needs a supervisor or a fraud manager. `export_data` asks for it: target
 * `payments` with the exact list as its parameters, or a report run's ID. Approving it changes
 * nothing by itself; it lets the maker take that one file for 24 hours.
 */
@Component
class ExportApprovals(
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val settings: Settings,
    private val jdbc: JdbcClient,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.EXPORT_DATA)

    fun state(s: Session, target: String, rows: Int): String = when {
        !policy.view(customRoles.user(s), PERMISSION).allow -> "denied"
        rows > limit(s.tenant) && !approved(s, target, emptyMap()) -> "needs_approval"
        else -> "allowed"
    }

    fun permitted(s: Session) {
        val d = policy.view(customRoles.user(s), PERMISSION)
        if (!d.allow) throw refused(d)
    }

    fun limit(tenant: String): Int = settings.number(tenant, Settings.EXPORT_ROWS)

    /** The maker's own approval of exactly this file, given in the last 24 hours. */
    fun approved(s: Session, target: String, params: Map<String, Any?>): Boolean = jdbc.sql(
        """
        SELECT params FROM actions WHERE tenant_id = :t AND maker_id = :u AND action = :a AND target = :target AND status = 'DONE'
          AND decided_at > :since
        """.trimIndent(),
    ).param("t", s.tenant).param("u", s.userId).param("a", Catalog.EXPORT_DATA).param("target", target)
        .param("since", Timestamp.from(clock.instant().minus(VALID)))
        .query(String::class.java).list().any { JSONObjectUtils.parse(it) == params }

    /** Refuses [rows] rows above the bank's limit until someone else has approved them. */
    fun require(s: Session, target: String, params: Map<String, Any?>, rows: Int) {
        if (rows > limit(s.tenant) && !approved(s, target, params)) {
            throw ApiProblem(
                HttpStatus.CONFLICT,
                NEEDS_APPROVAL,
                "over ${limit(s.tenant)} rows; a supervisor or a fraud manager approves it",
            )
        }
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (reason.isBlank() || reason.length > 500) throw badRequest("REASON_REQUIRED", "give a reason of up to 500 characters")
        if (target == PaymentExport.TARGET) return PaymentExport.check(params)
        params.keys.firstOrNull()?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        val known =
            jdbc.sql("SELECT count(*) FROM report_runs WHERE tenant_id = :t AND id = :id").param("t", s.tenant).param("id", target)
                .query(Int::class.java).single()
        if (known == 0) throw badRequest("INVALID_TARGET", "the target is \"payments\" or a report run")
    }

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>) =
        GatewayResult(204, null)

    companion object {
        const val PERMISSION = "data.export"
        const val NEEDS_APPROVAL = "EXPORT_NEEDS_APPROVAL"
        private val VALID = Duration.ofHours(24)
    }
}
