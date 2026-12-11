package example.facepal.dashboardbff.support

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import example.facepal.dashboardbff.auth.OidcClient
import org.junit.jupiter.api.Assumptions
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.Date
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** A clock the tests move by hand; shared by the BFF and the fake identity provider. */
object TestClock : Clock() {
    @Volatile var now: Instant = Instant.parse("2026-12-01T09:00:00Z")

    fun advance(d: Duration) {
        now = now.plus(d)
    }

    override fun instant(): Instant = now

    override fun getZone(): ZoneId = ZoneId.of("UTC")

    override fun withZone(zone: ZoneId?): Clock = this
}

fun form(body: String): Map<String, String> = body.split('&').filter { it.contains('=') }.associate {
    val (k, v) = it.split('=', limit = 2)
    URLDecoder.decode(k, Charsets.UTF_8) to URLDecoder.decode(v, Charsets.UTF_8)
}

private fun HttpExchange.reply(status: Int, body: String, type: String = "application/json") {
    responseHeaders.add("Content-Type", type)
    val bytes = body.toByteArray()
    sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
    if (bytes.isNotEmpty()) responseBody.use { it.write(bytes) }
    close()
}

/**
 * A stand-in for the bank's Keycloak realm: JWKS and token endpoints, RSA key generated now. The
 * token endpoint checks the client secret and the PKCE verifier like Keycloak does.
 */
class FakeIdp(private val clientId: String, val clientSecret: String) {
    private val key = RSAKeyGenerator(2048).keyID("test-1").keyUse(KeyUse.SIGNATURE).generate()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base = "http://127.0.0.1:${server.address.port}"
    val issuer = "$base/realms/bank-sbka"

    data class Grant(val challenge: String, val redirectUri: String, val claims: JWTClaimsSet)

    private val grants = ConcurrentHashMap<String, Grant>()

    init {
        server.createContext("/certs") { it.reply(200, JWKSet(key.toPublicJWK()).toString()) }
        server.createContext("/token") { ex ->
            val f = form(ex.requestBody.readAllBytes().decodeToString())
            val grant = grants.remove(f["code"])
            when {
                f["client_id"] != clientId || f["client_secret"] != clientSecret -> ex.reply(401, """{"error":"invalid_client"}""")
                grant == null -> ex.reply(400, """{"error":"invalid_grant"}""")
                OidcClient.challenge(f["code_verifier"] ?: "") != grant.challenge -> ex.reply(400, """{"error":"invalid_grant"}""")
                f["redirect_uri"] != grant.redirectUri -> ex.reply(400, """{"error":"invalid_grant"}""")
                else -> {
                    val jwt =
                        SignedJWT(JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.keyID).type(JOSEObjectType.JWT).build(), grant.claims)
                    jwt.sign(RSASSASigner(key))
                    ex.reply(200, JSONObjectUtils.toJSONString(mapOf("id_token" to jwt.serialize(), "token_type" to "Bearer")))
                }
            }
        }
        server.start()
    }

    /**
     * What Keycloak does when the user signs in: reads the authorize URL the BFF sent the browser
     * to and returns the code. [tamper] can change the claims to test the BFF's checks.
     */
    fun signIn(
        authorizeUrl: String,
        sub: String,
        roles: List<String>,
        amr: List<String> = listOf("pwd", "otp"),
        elevated: Boolean = false,
        tamper: (JWTClaimsSet.Builder) -> Unit = {},
    ): String {
        val q = form(URI.create(authorizeUrl).rawQuery)
        check(q["code_challenge_method"] == "S256" && q["response_type"] == "code" && q["client_id"] == clientId)
        val now = TestClock.instant()
        val claims =
            JWTClaimsSet.Builder()
                .issuer(issuer)
                .audience(clientId)
                .subject(sub)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", q["nonce"])
                .claim("amr", amr)
                .claim("realm_access", mapOf("roles" to roles + "offline_access"))
                .claim("name", "Test $sub")
                .apply { if (elevated) claim("dashboard_elevated", true) }
                .apply(tamper)
                .build()
        val code = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        grants[code] = Grant(q.getValue("code_challenge"), q.getValue("redirect_uri"), claims)
        return code
    }
}

/** The FacePal Gateway as the BFF sees it: an OAuth token endpoint and recorded calls. */
class FakeGateway {
    data class Call(val method: String, val path: String, val headers: Map<String, String>, val body: String, val query: String? = null)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base = "http://127.0.0.1:${server.address.port}"
    val calls = CopyOnWriteArrayList<Call>()

    /** The next answers, by path suffix; default 200 {}. */
    val answers = ConcurrentHashMap<String, ArrayDeque<Pair<Int, String>>>()

    init {
        server.createContext("/token") { ex ->
            val f = form(ex.requestBody.readAllBytes().decodeToString())
            if (f["grant_type"] != "client_credentials" || f["client_secret"] != SECRET) {
                ex.reply(401, """{"error":"invalid_client"}""")
            } else {
                ex.reply(200, """{"access_token":"gw-token","expires_in":600,"token_type":"Bearer"}""")
            }
        }
        server.createContext("/v1") { ex ->
            val headers = ex.requestHeaders.entries.associate { it.key.lowercase() to it.value.first() }
            val path = ex.requestURI.path.removePrefix("/v1")
            calls += Call(ex.requestMethod, path, headers, ex.requestBody.readAllBytes().decodeToString(), ex.requestURI.rawQuery)
            val answer = answers.entries.firstOrNull { path.endsWith(it.key) }?.value?.removeFirstOrNull() ?: (200 to "{}")
            if (headers["authorization"] !=
                "Bearer gw-token"
            ) {
                ex.reply(401, """{"code":"UNAUTHENTICATED"}""")
            } else {
                ex.reply(answer.first, answer.second)
            }
        }
        server.start()
    }

    fun answer(pathSuffix: String, status: Int, body: String) {
        answers.getOrPut(pathSuffix) { ArrayDeque() }.add(status to body)
    }

    companion object {
        const val SECRET = "gateway-test-secret"
    }
}

/**
 * A real OPA serving services/dashboard-bff/policy, from OPA_BIN or PATH. Skipped when missing,
 * unless FACEPAL_REQUIRE_OPA=1 (CI).
 */
object LocalOpa {
    val url: String by lazy { start() }

    private fun binary(): String? {
        System.getenv("OPA_BIN")?.let { if (File(it).canExecute()) return it }
        return System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "opa") }.firstOrNull { it.canExecute() }?.path
    }

    private fun start(): String {
        val bin = binary()
        if (bin == null) {
            check(System.getenv("FACEPAL_REQUIRE_OPA") != "1") { "opa not found and FACEPAL_REQUIRE_OPA=1" }
            Assumptions.abort<Unit>("opa binary not installed (set OPA_BIN)")
        }
        val dir = System.getProperty("dashboard.policyDir") ?: "policy"
        val port = ServerSocket(0).use { it.localPort }
        val log = Files.createTempFile("opa", ".log").toFile()
        val p =
            ProcessBuilder(bin, "run", "--server", "--addr", "127.0.0.1:$port", "--log-level", "error", "--disable-telemetry", dir)
                .redirectErrorStream(true)
                .redirectOutput(log)
                .start()
        Runtime.getRuntime().addShutdownHook(Thread { p.destroy() })
        val url = "http://127.0.0.1:$port"
        val http = HttpClient.newHttpClient()
        repeat(100) {
            val up =
                runCatching {
                    http.send(
                        HttpRequest.newBuilder(URI.create("$url/health")).build(),
                        HttpResponse.BodyHandlers.discarding(),
                    ).statusCode() ==
                        200
                }
            if (up.getOrDefault(false)) return url
            check(p.isAlive) { "opa exited: ${log.readText()}" }
            Thread.sleep(100)
        }
        error("opa did not start: ${log.readText()}")
    }
}
