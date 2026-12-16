package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.notify.Notifications
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** The Notification centre (NT-01, ADR-0046): the user's notifications, a summary for the header, and acknowledging one. */
@RestController
class NotificationsController(private val notifications: Notifications) {
    @GetMapping("/api/notifications")
    fun list(
        request: HttpServletRequest,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = notifications.list(SessionInterceptor.session(request), state, cursor)

    @GetMapping("/api/notifications/summary")
    fun summary(request: HttpServletRequest): Map<String, Any?> = notifications.summary(SessionInterceptor.session(request))

    @PostMapping("/api/notifications/{id}/acknowledge")
    fun acknowledge(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestHeader("Idempotency-Key") key: String,
    ): Map<String, Any?> = notifications.acknowledge(SessionInterceptor.session(request), id, key)
}
