package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.auth.OidcClient.Companion.constantTimeEquals
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.auth.Sessions
import example.facepal.kit.ApiProblem
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseCookie
import org.springframework.stereotype.Component
import org.springframework.web.servlet.HandlerInterceptor
import org.springframework.web.servlet.config.annotation.InterceptorRegistry
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import java.time.Duration

/**
 * The dashboard's cookies (ADR-0026). The session cookie is `__Host-` (Secure, Path=/, no
 * Domain), HttpOnly and SameSite=Strict. The short-lived sign-in cookie is SameSite=Lax because
 * the identity provider's redirect back is a cross-site navigation. Plain-HTTP local runs drop
 * the `__Host-` prefix, which browsers only accept with Secure.
 */
@Component
class Cookies(private val props: DashboardProperties) {
    private val secure get() = props.session.secureCookies
    val session get() = if (secure) "__Host-facepal-session" else "facepal-session"
    val login get() = if (secure) "__Host-facepal-login" else "facepal-login"

    fun session(value: String, maxAge: Duration): String = cookie(session, value, maxAge, "Strict")

    fun login(value: String): String = cookie(login, value, props.session.loginTimeout, "Lax")

    fun clear(name: String, sameSite: String): String = cookie(name, "", Duration.ZERO, sameSite)

    fun read(request: HttpServletRequest, name: String): String? = request.cookies?.firstOrNull { it.name == name }?.value

    private fun cookie(name: String, value: String, maxAge: Duration, sameSite: String) =
        ResponseCookie.from(name, value).httpOnly(true).secure(secure).path("/").maxAge(maxAge).sameSite(sameSite).build().toString()
}

/**
 * Every /api request needs a live session; every write also needs the session's CSRF token in
 * `X-CSRF-Token` (defence in depth next to SameSite=Strict).
 */
@Component
class SessionInterceptor(private val sessions: Sessions, private val cookies: Cookies) : HandlerInterceptor {
    override fun preHandle(request: HttpServletRequest, response: HttpServletResponse, handler: Any): Boolean {
        val token = cookies.read(request, cookies.session)
        val session = sessions.resolve(token) ?: throw ApiProblem(HttpStatus.UNAUTHORIZED, "SESSION_REQUIRED", "sign in")
        if (request.method !in setOf("GET", "HEAD") && !constantTimeEquals(request.getHeader(CSRF_HEADER), session.csrf)) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "CSRF_TOKEN_INVALID", "the request did not come from the dashboard")
        }
        request.setAttribute(SESSION, session)
        request.setAttribute(TOKEN, token)
        return true
    }

    companion object {
        const val CSRF_HEADER = "X-CSRF-Token"
        const val SESSION = "dashboard.session"
        const val TOKEN = "dashboard.token"

        fun session(request: HttpServletRequest) = request.getAttribute(SESSION) as Session
    }
}

@Configuration
class WebConfig(private val interceptor: SessionInterceptor) : WebMvcConfigurer {
    override fun addInterceptors(registry: InterceptorRegistry) {
        registry.addInterceptor(interceptor).addPathPatterns("/api/**", "/auth/logout")
    }
}
