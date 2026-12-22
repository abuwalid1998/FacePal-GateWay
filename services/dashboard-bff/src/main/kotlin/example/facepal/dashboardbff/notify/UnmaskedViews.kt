package example.facepal.dashboardbff.notify

import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.audit.AuditLog
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.LocalDate

/**
 * BR-10 (ADR-0080): a user who opened unmasked customer data more often in one of the bank's days
 * than its limit allows is named to the supervisors, once a day. Nothing is blocked: the
 * supervisor asks. The count is the audit log's own.
 */
@Component
class UnmaskedViews(
    private val props: DashboardProperties,
    private val settings: Settings,
    private val audit: AuditLog,
    private val notifications: Notifications,
    private val clock: Clock,
) {
    @Scheduled(fixedDelayString = "\${dashboard-bff.notify.views-every:PT1M}")
    fun tick() {
        val zone = settings.zone(props.tenant) ?: Settings.DEFAULT_ZONE
        val today = LocalDate.ofInstant(clock.instant(), zone)
        val limit = settings.number(props.tenant, Settings.UNMASKED_VIEWS)
        audit.unmaskedViewers(props.tenant, today.atStartOfDay(zone).toInstant(), limit).forEach { user ->
            notifications.raise(
                props.tenant,
                NewNotification("views.over_limit", "HIGH", Recipient.Role("SUP"), user, null, "views:$user:$today"),
            )
        }
    }
}
