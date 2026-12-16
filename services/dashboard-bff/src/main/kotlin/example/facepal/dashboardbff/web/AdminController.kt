package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.admin.Roles
import example.facepal.dashboardbff.admin.Users
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Administration reads (AD-02, AD-03, ADR-0045); the changes themselves are actions. */
@RestController
class AdminController(private val users: Users, private val roles: Roles) {
    @GetMapping("/api/admin/users")
    fun users(
        request: HttpServletRequest,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = users.list(SessionInterceptor.session(request), q, cursor)

    @GetMapping("/api/admin/roles")
    fun roles(request: HttpServletRequest): Map<String, Any?> = roles.read(SessionInterceptor.session(request))
}
