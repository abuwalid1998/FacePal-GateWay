package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import example.facepal.dashboardbff.support.form
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import java.net.URI
import java.time.Duration

/** ADR-0026 sign-in, AD-04 sessions and the BRD dashboard map. */
class SignInTest : BffTest() {
    @Test
    fun `sign-in uses the code flow with PKCE S256, a state and a nonce`() {
        val r = mvc.get("/auth/login").andReturn().response
        assertEquals(302, r.status)
        val q = form(URI.create(r.getHeader("Location")!!).rawQuery)
        assertEquals("code", q["response_type"])
        assertEquals("S256", q["code_challenge_method"])
        assertEquals("https://dashboard.sbka.test/auth/callback", q["redirect_uri"])
        assertTrue(q.getValue("state").length >= 43 && q.getValue("nonce").length >= 43 && q.getValue("code_challenge").length == 43)
        val cookie = r.getHeader("Set-Cookie")!!
        assertTrue(
            cookie.startsWith("__Host-facepal-login=") && "HttpOnly" in cookie && "Secure" in cookie && "SameSite=Lax" in cookie,
            cookie,
        )
    }

    @Test
    fun `the session cookie is __Host-, HttpOnly, Secure and SameSite=Strict`() {
        val r = callback("u_ops_1", listOf("OPS")).andReturn().response
        assertEquals(200, r.status)
        val cookie = r.getHeaders("Set-Cookie").first { it.startsWith("__Host-facepal-session=") }
        listOf("HttpOnly", "Secure", "SameSite=Strict", "Path=/").forEach { assertTrue(it in cookie, "$it missing: $cookie") }
        assertTrue("Domain" !in cookie)
        assertTrue("url=/" in r.contentAsString)
    }

    @Test
    fun `AD-04 a sign-in without a second factor is refused`() {
        callback("u_ops_2", listOf("OPS"), amr = listOf("pwd")).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MFA_REQUIRED") }
        }
    }

    @Test
    fun `the callback needs the state cookie of the browser that started the sign-in`() {
        val start = mvc.get("/auth/login").andReturn().response
        val location = start.getHeader("Location")!!
        val state = form(URI.create(location).rawQuery).getValue("state")
        val code = idp.signIn(location, "u_x", listOf("OPS"))
        mvc.get("/auth/callback") {
            param("code", code)
            param("state", state)
            cookie(Cookie("__Host-facepal-login", "someone-else"))
        }.andExpect { jsonPath("$.code") { value("LOGIN_STATE_MISMATCH") } }
        // The same state cannot be used twice either.
        val login = Cookie("__Host-facepal-login", state)
        mvc.get("/auth/callback") {
            param("code", code)
            param("state", state)
            cookie(login)
        }.andExpect { status { isOk() } }
        mvc.get("/auth/callback") {
            param("code", code)
            param("state", state)
            cookie(login)
        }.andExpect { jsonPath("$.code") { value("LOGIN_EXPIRED") } }
    }

    @Test
    fun `api calls need a session`() {
        mvc.get("/api/me").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("SESSION_REQUIRED") }
        }
    }

    @Test
    fun `dashboard map - each user sees only the modules their role allows`() {
        val csa = signIn("u_csa_1", "CSA")
        csa.get("/api/me").andExpect {
            jsonPath("$.roles[0]") { value("CSA") }
            jsonPath("$.modules[?(@ == 'transactions')]") { exists() }
            jsonPath("$.modules[?(@ == 'fraud_centre')]") { doesNotExist() }
            jsonPath("$.modules[?(@ == 'administration')]") { doesNotExist() }
        }
        signIn("u_eng_1", "ENG").get("/api/me").andExpect {
            jsonPath("$.modules[?(@ == 'integrations')]") { exists() }
            jsonPath("$.modules[?(@ == 'transactions')]") { doesNotExist() }
        }
    }

    @Test
    fun `AD-04 a session ends after 15 idle minutes`() {
        val b = signIn("u_idle", "VWR")
        TestClock.advance(Duration.ofMinutes(14))
        b.get("/api/me").andExpect { status { isOk() } }
        TestClock.advance(Duration.ofMinutes(15))
        b.get("/api/me").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `AD-04 a session ends 8 hours after sign-in however busy`() {
        val b = signIn("u_busy", "VWR")
        repeat(34) {
            TestClock.advance(Duration.ofMinutes(14))
            b.get("/api/me").andExpect { status { isOk() } }
        }
        TestClock.advance(Duration.ofMinutes(14)) // 8 h 10 min
        b.get("/api/me").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `AD-04 one session per user - a new sign-in ends the old one`() {
        val first = signIn("u_twice", "OPS")
        val second = signIn("u_twice", "OPS")
        first.get("/api/me").andExpect { status { isUnauthorized() } }
        second.get("/api/me").andExpect { status { isOk() } }
    }

    @Test
    fun `writes need the session's CSRF token`() {
        val b = signIn("u_csrf", "OPS")
        mvc.perform(
            org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/actions")
                .cookie(b.cookie)
                .header("Idempotency-Key", "k1")
                .header("X-CSRF-Token", "wrong")
                .contentType("application/json")
                .content("""{"action":"send_inquiry","target":"pay_1","reason":"customer asked"}"""),
        ).andExpect { assertEquals(403, it.response.status) }
            .andExpect { assertTrue("CSRF_TOKEN_INVALID" in it.response.contentAsString) }
    }

    @Test
    fun `sign-out ends the session and clears the cookie`() {
        val b = signIn("u_out", "OPS")
        b.post("/auth/logout").andExpect {
            status { isOk() }
            header { string("Set-Cookie", org.hamcrest.Matchers.containsString("Max-Age=0")) }
        }
        b.get("/api/me").andExpect { status { isUnauthorized() } }
    }
}
