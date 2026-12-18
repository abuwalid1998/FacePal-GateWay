package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.admin.AuditReads
import example.facepal.dashboardbff.admin.Maintenance
import example.facepal.dashboardbff.admin.Roles
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.admin.Users
import example.facepal.dashboardbff.notify.Routes
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Administration reads (AD-02, AD-03, AD-05, AD-07, IN-08, ADR-0045); the changes themselves are actions. */
@RestController
class AdminController(
    private val users: Users,
    private val roles: Roles,
    private val settings: Settings,
    private val auditReads: AuditReads,
    private val maintenance: Maintenance,
    private val routes: Routes,
) {
    @GetMapping("/api/admin/users")
    fun users(
        request: HttpServletRequest,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = users.list(SessionInterceptor.session(request), q, cursor)

    @GetMapping("/api/admin/roles")
    fun roles(request: HttpServletRequest): Map<String, Any?> = roles.read(SessionInterceptor.session(request))

    @GetMapping("/api/admin/settings")
    fun settings(request: HttpServletRequest): Map<String, Any?> = settings.read(SessionInterceptor.session(request))

    @GetMapping("/api/audit")
    fun audit(request: HttpServletRequest): Map<String, Any?> =
        auditReads.search(SessionInterceptor.session(request), QUERY.associateWith { request.getParameter(it) })

    @GetMapping("/api/integrations/maintenance")
    fun maintenance(request: HttpServletRequest): Map<String, Any?> = maintenance.list(SessionInterceptor.session(request))

    /** NT-02 (ADR-0046): the routes to the bank's email, SMS and chat; changed by `change_notification_routes`. */
    @GetMapping("/api/admin/notification-routes")
    fun routes(request: HttpServletRequest): Map<String, Any?> = routes.read(SessionInterceptor.session(request))

    companion object {
        private val QUERY = listOf("event", "user", "from", "to", "cursor")
    }
}
