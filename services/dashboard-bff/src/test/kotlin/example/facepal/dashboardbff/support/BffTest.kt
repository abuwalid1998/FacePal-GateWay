package example.facepal.dashboardbff.support

import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.nio.file.Files
import java.time.Clock
import java.util.UUID

/** A signed-in browser: its session cookie and the CSRF token /api/me gave it. */
data class Browser(val cookie: Cookie, val csrf: String, val userId: String)

@TestConfiguration
class TestClockConfig {
    @Bean
    @Primary
    fun testClock(): Clock = TestClock
}

/**
 * The BFF against real PostgreSQL, Vault (Transit key `dashboard-bff`, ecdsa-p256) and OPA
 * (services/dashboard-bff/policy), with a fake identity provider and gateway whose keys and
 * secrets are made now. One Spring context is shared by every test class that extends this.
 */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "dashboard-bff.tenant=sbka",
        "dashboard-bff.public-url=https://dashboard.sbka.test",
        "dashboard-bff.actions.sweep=PT24H",
        "dashboard-bff.siem.every=PT24H",
        "dashboard-bff.reports.every=PT24H",
    ],
)
@AutoConfigureMockMvc
@Import(TestClockConfig::class)
abstract class BffTest {
    @Autowired lateinit var mvc: MockMvc

    companion object {
        val idp = FakeIdp("dashboard-bff", "oidc-" + UUID.randomUUID())
        val gateway = FakeGateway()
        val keycloak = FakeKeycloakAdmin()
        val siem = FakeSiem()
        val relay = FakeRelay()
        val sftp = FakeSftp()
        private val secrets: File = Files.createTempDirectory("bff-secrets").toFile()

        /** A stand-in for web/dashboard/dist. */
        private val site: File =
            Files.createTempDirectory("bff-site").toFile().also {
                File(it, "index.html").writeText("<!doctype html><html><body><div id=\"root\"></div></body></html>")
                File(it, "assets").mkdirs()
                File(it, "assets/app-1a2b.js").writeText("console.log(1)")
            }

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "dashboard_bff_test")
            val vault = LocalVault.server
            val key = vault.post("/v1/transit/keys/dashboard-bff", """{"type":"ecdsa-p256","exportable":false}""")
            check(key.statusCode() in 200..299) { "transit key: ${key.statusCode()}" }
            File(secrets, "oidc").writeText(idp.clientSecret)
            File(secrets, "gateway").writeText(FakeGateway.SECRET)
            File(secrets, "keycloak").writeText(FakeKeycloakAdmin.SECRET)
            r.add("dashboard-bff.transit.address") { vault.address }
            r.add("dashboard-bff.transit.token-file") { vault.tokenFile }
            r.add("dashboard-bff.opa.url") { LocalOpa.url }
            r.add("dashboard-bff.oidc.issuer") { idp.issuer }
            r.add("dashboard-bff.oidc.authorization-endpoint") { "${idp.issuer}/protocol/openid-connect/auth" }
            r.add("dashboard-bff.oidc.token-endpoint") { "${idp.base}/token" }
            r.add("dashboard-bff.oidc.jwks-uri") { "${idp.base}/certs" }
            r.add("dashboard-bff.oidc.client-secret-file") { File(secrets, "oidc").path }
            r.add("dashboard-bff.gateway.url") { "${gateway.base}/v1" }
            r.add("dashboard-bff.gateway.token-url") { "${gateway.base}/token" }
            r.add("dashboard-bff.gateway.client-id") { "dashboard-bff-sbka" }
            r.add("dashboard-bff.gateway.client-secret-file") { File(secrets, "gateway").path }
            r.add("dashboard-bff.keycloak-admin.url") { keycloak.base }
            r.add("dashboard-bff.keycloak-admin.realm") { keycloak.realm }
            r.add("dashboard-bff.keycloak-admin.token-url") { "${keycloak.base}/realms/${keycloak.realm}/protocol/openid-connect/token" }
            r.add("dashboard-bff.keycloak-admin.client-secret-file") { File(secrets, "keycloak").path }
            r.add("dashboard-bff.siem.address") { siem.address }
            r.add("dashboard-bff.static-dir") { site.path }
            r.add("dashboard-bff.siem.ca-file") { siem.caFile.path }
            // The cell is read only when a test asks (CellNotifier.poll): the fake gateway's answers are queued per path.
            r.add("dashboard-bff.notify.cell-enabled") { "false" }
            r.add("dashboard-bff.sftp.address") { sftp.address }
            r.add("dashboard-bff.sftp.user") { FakeSftp.USER }
            r.add("dashboard-bff.sftp.key-file") { sftp.clientKey.path }
            r.add("dashboard-bff.sftp.host-key") { sftp.hostKey }
            r.add("dashboard-bff.sftp.directory") { "facepal" }
            r.add("dashboard-bff.relay.url") { relay.url }
            r.add("dashboard-bff.relay.ca-file") { relay.caFile.path }
        }
    }

    @BeforeEach
    fun resetFakes() {
        gateway.calls.clear()
        gateway.answers.clear()
        keycloak.reset()
    }

    /** Starts the sign-in, lets the fake IdP sign [sub] in and returns the callback's answer. */
    fun callback(sub: String, roles: List<String>, amr: List<String> = listOf("pwd", "otp"), elevated: Boolean = false): ResultActionsDsl {
        val start = mvc.get("/auth/login").andReturn().response
        val location = start.getHeader("Location")!!
        val loginCookie = start.getHeader("Set-Cookie")!!.substringBefore(';').split('=', limit = 2)
        val state = form(java.net.URI.create(location).rawQuery).getValue("state")
        val code = idp.signIn(location, sub, roles, amr, elevated)
        return mvc.get("/auth/callback") {
            param("code", code)
            param("state", state)
            cookie(Cookie(loginCookie[0], loginCookie[1]))
        }
    }

    fun signIn(sub: String, vararg roles: String, elevated: Boolean = false): Browser {
        val response = callback(sub, roles.toList(), elevated = elevated).andReturn().response
        check(response.status == 200) { "sign-in failed: ${response.status} ${response.contentAsString}" }
        val session = response.getHeaders("Set-Cookie").first {
            it.startsWith("__Host-facepal-session=")
        }.substringBefore(';').substringAfter('=')
        val cookie = Cookie("__Host-facepal-session", session)
        val me = mvc.get("/api/me") { cookie(cookie) }.andReturn().response.contentAsString
        val csrf = Regex("\"csrf_token\":\"([^\"]+)\"").find(me)!!.groupValues[1]
        return Browser(cookie, csrf, sub)
    }

    fun Browser.get(path: String): ResultActionsDsl {
        val c = cookie
        return mvc.get(path) { cookie(c) }
    }

    fun Browser.post(path: String, json: String = "{}", key: String = UUID.randomUUID().toString()): ResultActionsDsl {
        val c = cookie
        val token = csrf
        return mvc.post(path) {
            cookie(c)
            header("X-CSRF-Token", token)
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = json
        }
    }
}
