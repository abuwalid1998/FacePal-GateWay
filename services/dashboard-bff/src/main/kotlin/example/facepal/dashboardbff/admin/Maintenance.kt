package example.facepal.dashboardbff.admin

import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/** A window in force: what the status answer shows beside the measured state (IN-08). */
data class ActiveWindow(val id: String, val endsAt: Instant)

/**
 * Planned maintenance windows per service (IN-08, ADR-0045). `schedule_maintenance` (target the
 * service; `starts_at` and `ends_at`, at most 72 hours, starting within 90 days) needs a second
 * engineer; `cancel_maintenance` (target the window) ends one early and needs nobody, since it
 * hides nothing. Inside a window the dashboard shows MAINTENANCE and raises nothing for the
 * service; the cells measure as before.
 */
@Component
class Maintenance(
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.SCHEDULE_MAINTENANCE, Catalog.CANCEL_MAINTENANCE)

    /** Windows that end in the future or ended in the last 30 days, the latest start first. */
    fun list(s: Session): Map<String, Any?> {
        val user = customRoles.user(s)
        val d = policy.view(user, "integrations.status")
        if (!d.allow) throw refused(d)
        val now = clock.instant()
        val items =
            jdbc.sql(
                """
                SELECT id, service, starts_at, ends_at, cancelled_at FROM maintenance_windows
                WHERE tenant_id = :t AND ends_at > :since ORDER BY starts_at DESC, id LIMIT 100
                """.trimIndent(),
            ).param("t", s.tenant)
                .param("since", Timestamp.from(now.minus(Duration.ofDays(30))))
                .query { rs, _ ->
                    val starts = rs.getTimestamp(3).toInstant()
                    val ends = rs.getTimestamp(4).toInstant()
                    val cancelled = rs.getTimestamp(5)?.toInstant()
                    val state =
                        when {
                            cancelled != null -> "CANCELLED"
                            !ends.isAfter(now) -> "ENDED"
                            !starts.isAfter(now) -> "ACTIVE"
                            else -> "SCHEDULED"
                        }
                    linkedMapOf(
                        "id" to rs.getString(1),
                        "service" to rs.getString(2),
                        "starts_at" to starts.toString(),
                        "ends_at" to ends.toString(),
                        "cancelled_at" to cancelled?.toString(),
                        "state" to state,
                    ).filterValues { it != null }
                }.list()
        return mapOf(
            "items" to items,
            "allowed_actions" to listOf(Catalog.SCHEDULE_MAINTENANCE, Catalog.CANCEL_MAINTENANCE).filter { policy.act(user, it).allow },
        )
    }

    /** The windows in force now, by service. */
    fun active(tenant: String): Map<String, ActiveWindow> {
        val now = Timestamp.from(clock.instant())
        return jdbc.sql(
            """
            SELECT service, id, ends_at FROM maintenance_windows
            WHERE tenant_id = :t AND cancelled_at IS NULL AND starts_at <= :now AND ends_at > :now ORDER BY ends_at
            """.trimIndent(),
        ).param("t", tenant)
            .param("now", now)
            .query { rs, _ -> rs.getString(1) to ActiveWindow(rs.getString(2), rs.getTimestamp(3).toInstant()) }
            .list()
            .reversed()
            .toMap()
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (reason.isBlank() || reason.length > 500) throw badRequest("REASON_REQUIRED", "give a reason of up to 500 characters")
        if (action == Catalog.CANCEL_MAINTENANCE) {
            if (!WINDOW.matches(target)) throw badRequest("INVALID_TARGET", "target is the window's ID")
            params.keys.firstOrNull()?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
            val ends =
                jdbc.sql("SELECT ends_at FROM maintenance_windows WHERE tenant_id = :t AND id = :id AND cancelled_at IS NULL")
                    .param("t", s.tenant)
                    .param("id", target)
                    .query { rs, _ -> rs.getTimestamp(1).toInstant() }
                    .optional()
                    .orElse(null)
            if (ends == null || !ends.isAfter(clock.instant())) throw badRequest("WINDOW_OVER", "no such window in force or to come")
            return
        }
        if (target !in SERVICES) throw badRequest("INVALID_TARGET", "target is a service the status page names")
        params.keys.firstOrNull {
            it !in setOf("starts_at", "ends_at")
        }?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        val starts = instant(params, "starts_at")
        val ends = instant(params, "ends_at")
        val now = clock.instant()
        if (starts.isAfter(now.plus(MAX_AHEAD))) throw badRequest("INVALID_PARAMETER:starts_at", "a window starts within 90 days")
        if (!ends.isAfter(starts) || Duration.between(starts, ends) > MAX_LENGTH || !ends.isAfter(now)) {
            throw badRequest("INVALID_PARAMETER:ends_at", "a window ends after it starts, in the future, at most 72 hours later")
        }
    }

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val now = clock.instant()
        if (action == Catalog.CANCEL_MAINTENANCE) {
            val n =
                jdbc.sql(
                    "UPDATE maintenance_windows SET cancelled_at = :now WHERE tenant_id = :t AND id = :id AND cancelled_at IS NULL AND ends_at > :now",
                ).param("now", Timestamp.from(now)).param("t", tenant).param("id", target).update()
            if (n == 0) return GatewayResult(409, "WINDOW_OVER")
            audit.append(
                tenant,
                "system",
                emptyList(),
                "maintenance.cancelled",
                "$target:$actionId",
                "CANCELLED",
                change = Change(null, mapOf("cancelled" to true)),
            )
            return GatewayResult(204, null)
        }
        val id = "mw_" + actionId.removePrefix("act_")
        val n =
            jdbc.sql(
                """
                INSERT INTO maintenance_windows (tenant_id, id, service, starts_at, ends_at, action_id, created_at)
                VALUES (:t, :id, :service, :starts, :ends, :a, :now) ON CONFLICT (tenant_id, id) DO NOTHING
                """.trimIndent(),
            ).param("t", tenant)
                .param("id", id)
                .param("service", target)
                .param("starts", Timestamp.from(instant(params, "starts_at")))
                .param("ends", Timestamp.from(instant(params, "ends_at")))
                .param("a", actionId)
                .param("now", Timestamp.from(now))
                .update()
        if (n > 0) {
            val change = Change(null, mapOf("service" to target, "starts_at" to params["starts_at"], "ends_at" to params["ends_at"]))
            audit.append(tenant, "system", emptyList(), "maintenance.scheduled", "$target:$id:$actionId", "SCHEDULED", change = change)
        }
        return GatewayResult(204, null)
    }

    private fun instant(params: Map<String, Any?>, key: String): Instant {
        val v = params[key] as? String ?: throw badRequest("MISSING_PARAMETER:$key", "an ISO 8601 instant")
        return try {
            Instant.parse(v)
        } catch (e: DateTimeParseException) {
            throw badRequest("INVALID_PARAMETER:$key", "an ISO 8601 instant")
        }
    }

    companion object {
        /** What the status page names (ADR-0029): the measured services and those nothing measures yet. */
        val SERVICES = setOf("gateway", "iburaq", "connector", "iburaq_reconciliation", "buraq_rtgs", "idplus", "ffu_channel", "sdk")
        private val WINDOW = Regex("^mw_[0-9a-f]{1,37}$")
        private val MAX_LENGTH = Duration.ofHours(72)
        private val MAX_AHEAD = Duration.ofDays(90)
    }
}
