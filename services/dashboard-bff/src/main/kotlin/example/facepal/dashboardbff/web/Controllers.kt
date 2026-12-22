package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.actions.ActionView
import example.facepal.dashboardbff.actions.Actions
import example.facepal.dashboardbff.actions.BulkResult
import example.facepal.dashboardbff.actions.ProposeRequest
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.ChainCheck
import example.facepal.dashboardbff.auth.OidcClient.Companion.constantTimeEquals
import example.facepal.dashboardbff.auth.Sessions
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI

/** Sign-in and sign-out (ADR-0026). The browser never sees a token, only the session cookie. */
@RestController
class AuthController(private val sessions: Sessions, private val cookies: Cookies, private val props: DashboardProperties) {
    @GetMapping("/auth/login")
    fun login(): ResponseEntity<Void> {
        val start = sessions.startLogin()
        return ResponseEntity.status(HttpStatus.FOUND)
            .location(URI.create(start.redirect))
            .header(HttpHeaders.SET_COOKIE, cookies.login(start.state))
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .build()
    }

    /**
     * The identity provider's redirect back. The `state` must match the sign-in cookie set by
     * this browser. The answer is a page that moves on to `/` itself: after a cross-site
     * redirect, browsers would not send the new SameSite=Strict cookie with a 302's next request.
     */
    @GetMapping("/auth/callback")
    fun callback(
        request: HttpServletRequest,
        @RequestParam(required = false) code: String?,
        @RequestParam(required = false) state: String?,
        @RequestParam(required = false) error: String?,
    ): ResponseEntity<String> {
        if (error != null ||
            code == null ||
            state == null
        ) {
            throw ApiProblem(HttpStatus.UNAUTHORIZED, "SIGN_IN_FAILED", "sign-in was not completed")
        }
        if (!constantTimeEquals(cookies.read(request, cookies.login), state)) {
            throw ApiProblem(HttpStatus.UNAUTHORIZED, "LOGIN_STATE_MISMATCH", "start the sign-in again from this browser")
        }
        val created = sessions.finishLogin(state, code)
        val page =
            """<!doctype html><meta charset="utf-8"><meta http-equiv="refresh" content="0;url=/">""" +
                """<title>FacePal</title><a href="/">Continue</a>"""
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, cookies.session(created.token, props.session.maximum))
            .header(HttpHeaders.SET_COOKIE, cookies.clear(cookies.login, "Lax"))
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .header("Content-Security-Policy", "default-src 'none'")
            .contentType(MediaType.TEXT_HTML)
            .body(page)
    }

    @PostMapping("/auth/logout")
    fun logout(request: HttpServletRequest): ResponseEntity<Map<String, String?>> {
        val s = SessionInterceptor.session(request)
        sessions.logout(request.getAttribute(SessionInterceptor.TOKEN) as String, s)
        return ResponseEntity.ok()
            .header(HttpHeaders.SET_COOKIE, cookies.clear(cookies.session, "Strict"))
            .body(mapOf("logout_url" to props.oidc.endSessionEndpoint.ifBlank { null }))
    }
}

data class Me(
    val userId: String,
    val displayName: String?,
    val roles: List<String>,
    val modules: List<String>,
    val csrfToken: String,
    val expiresAt: String,
    /** The bank's own time zone, for every time the pages show and every time a form takes. */
    val timeZone: String,
)

data class DecisionNote(val note: String)

data class BulkApprove(val ids: List<String>)

@RestController
class ApiController(
    private val actions: Actions,
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val audit: AuditLog,
    private val settings: Settings,
) {
    /** Who is signed in and which modules their roles open (BRD 'Dashboard map'). */
    @GetMapping("/api/me")
    fun me(request: HttpServletRequest): Me {
        val s = SessionInterceptor.session(request)
        val menu = policy.menu(customRoles.user(s))
        val zone = (settings.zone(s.tenant) ?: Settings.DEFAULT_ZONE).id
        return Me(s.userId, s.displayName, s.roles, if (menu.allow) menu.modules else emptyList(), s.csrf, s.expiresAt.toString(), zone)
    }

    @PostMapping("/api/actions")
    fun propose(
        request: HttpServletRequest,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: ProposeRequest,
    ): ResponseEntity<ActionView> =
        ResponseEntity.status(HttpStatus.CREATED).body(actions.propose(SessionInterceptor.session(request), key, body))

    @GetMapping("/api/actions")
    fun list(request: HttpServletRequest, @RequestParam(required = false) status: String?): List<ActionView> =
        actions.list(SessionInterceptor.session(request), status)

    @GetMapping("/api/actions/{id}")
    fun get(request: HttpServletRequest, @PathVariable id: String): ActionView = actions.get(SessionInterceptor.session(request), id)

    @PostMapping("/api/actions/{id}/approve")
    fun approve(request: HttpServletRequest, @PathVariable id: String): ActionView =
        actions.approve(SessionInterceptor.session(request), id)

    @PostMapping("/api/actions/{id}/reject")
    fun reject(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: DecisionNote): ActionView =
        actions.decide(SessionInterceptor.session(request), id, "REJECTED", body.note)

    @PostMapping("/api/actions/{id}/return")
    fun sendBack(request: HttpServletRequest, @PathVariable id: String, @RequestBody body: DecisionNote): ActionView =
        actions.decide(SessionInterceptor.session(request), id, "RETURNED", body.note)

    @PostMapping("/api/actions/{id}/cancel")
    fun cancel(request: HttpServletRequest, @PathVariable id: String): ActionView = actions.cancel(SessionInterceptor.session(request), id)

    @PostMapping("/api/actions/approve-bulk")
    fun bulk(request: HttpServletRequest, @RequestBody body: BulkApprove): List<BulkResult> =
        actions.bulkApprove(SessionInterceptor.session(request), body.ids)

    /** Recomputes the audit chain (BRD 'Audit'); for roles that may read the audit log. */
    @GetMapping("/api/audit/verify")
    fun verifyAudit(request: HttpServletRequest): ChainCheck {
        val s = SessionInterceptor.session(request)
        val d = policy.view(customRoles.user(s), "admin.audit_log")
        if (!d.allow) throw ApiProblem(HttpStatus.FORBIDDEN, d.reason ?: "NOT_PERMITTED", "your roles do not include the audit log")
        val check = audit.verify(s.tenant)
        audit.append(s.tenant, s.userId, s.roles, "audit.verify", "audit_log", if (check.ok) "OK" else "BROKEN:${check.brokenAt}")
        return check
    }
}
