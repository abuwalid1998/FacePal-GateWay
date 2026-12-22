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

/**
 * The bank realm's admin API as UserRoles uses it: client-credentials token, a user's groups, the
 * `dashboard-<role>` groups, joining, leaving and logging out. Records every call.
 */
class FakeKeycloakAdmin {
    data class Call(val method: String, val path: String)

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val base = "http://127.0.0.1:${server.address.port}"
    val realm = "bank-sbka"
    val calls = CopyOnWriteArrayList<Call>()

    /** Group name to ID; the realm's eleven standard role groups unless a test removes one. */
    val groups = ConcurrentHashMap<String, String>()

    /** User ID to the IDs of their groups. */
    val members = ConcurrentHashMap<String, MutableSet<String>>()

    /** User ID to the user's representation (username, firstName, lastName, enabled, createdTimestamp). */
    val profiles = ConcurrentHashMap<String, MutableMap<String, Any?>>()

    /** User ID to the realm roles mapped to them directly (the bank's directory, through the IdP mappers). */
    val directRoles = ConcurrentHashMap<String, MutableList<String>>()

    fun addUser(id: String, username: String, name: String, directory: List<String>, groupNames: List<String>) {
        val (first, last) = name.split(' ', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        profiles[id] = mutableMapOf(
            "username" to username,
            "firstName" to first,
            "lastName" to last,
            "enabled" to true,
            "createdTimestamp" to 1_765_000_000_000L,
            "email" to "$username@bank.test",
        )
        directRoles[id] = directory.toMutableList()
        members[id] = groupNames.map { groups.getValue(it) }.toMutableSet()
    }

    /** While set, every admin call answers 503. */
    @Volatile var down = false

    init {
        reset()
        server.createContext("/realms/$realm/protocol/openid-connect/token") { ex ->
            val f = form(ex.requestBody.readAllBytes().decodeToString())
            if (f["grant_type"] != "client_credentials" || f["client_id"] != "dashboard-bff-admin" || f["client_secret"] != SECRET) {
                ex.reply(401, """{"error":"invalid_client"}""")
            } else {
                ex.reply(200, """{"access_token":"kc-admin-token","expires_in":300,"token_type":"Bearer"}""")
            }
        }
        server.createContext("/admin/realms/$realm") { ex ->
            val path = ex.requestURI.path.removePrefix("/admin/realms/$realm")
            calls += Call(ex.requestMethod, path)
            val parts = path.trim('/').split('/')
            when {
                ex.requestHeaders.getFirst("Authorization") != "Bearer kc-admin-token" -> ex.reply(401, "{}")
                down -> ex.reply(503, "{}")
                ex.requestMethod == "GET" && parts == listOf("users") -> {
                    val q = form(ex.requestURI.rawQuery.orEmpty())
                    val search = q["search"].orEmpty()
                    val first = q["first"]?.toInt() ?: 0
                    val max = q["max"]?.toInt() ?: 100
                    val found = profiles.entries.sortedBy { it.value["username"] as String }
                        .filter { (_, p) -> search.isEmpty() || (p["username"] as String).contains(search) }
                        .drop(first).take(max)
                        .map { (id, p) -> JSONObjectUtils.toJSONString(p + ("id" to id)) }
                    ex.reply(200, found.joinToString(",", "[", "]"))
                }
                ex.requestMethod == "GET" && parts == listOf("groups") -> {
                    val q = form(ex.requestURI.rawQuery.orEmpty())["search"].orEmpty()
                    val found = groups.filterKeys { it.contains(q) }.map { (n, id) -> """{"id":"$id","name":"$n","path":"/$n"}""" }
                    ex.reply(200, found.joinToString(",", "[", "]"))
                }
                parts.size >= 2 && parts[0] == "users" && !members.containsKey(parts[1]) -> ex.reply(404, """{"error":"User not found"}""")
                ex.requestMethod == "GET" && parts.size == 3 && parts[2] == "groups" -> {
                    val mine = members.getValue(parts[1]).map { id -> groups.entries.first { it.value == id }.key }
                    ex.reply(200, mine.joinToString(",", "[", "]") { """{"id":"${groups[it]}","name":"$it"}""" })
                }
                parts.size == 4 && parts[2] == "groups" && parts[3] in groups.values -> {
                    val mine = members.getValue(parts[1])
                    if (ex.requestMethod == "PUT") {
                        mine += parts[3]
                        ex.reply(204, "")
                    } else if (ex.requestMethod == "DELETE" && mine.remove(parts[3])) {
                        ex.reply(204, "")
                    } else {
                        ex.reply(404, "{}")
                    }
                }
                ex.requestMethod == "POST" && parts.size == 3 && parts[2] == "logout" -> ex.reply(204, "")
                ex.requestMethod == "GET" && parts.size == 4 && parts[2] == "role-mappings" && parts[3] == "realm" -> {
                    ex.reply(200, directRoles[parts[1]].orEmpty().joinToString(",", "[", "]") { """{"id":"r-$it","name":"$it"}""" })
                }
                ex.requestMethod == "GET" && parts.size == 2 ->
                    ex.reply(200, JSONObjectUtils.toJSONString(profiles.getValue(parts[1]) + ("id" to parts[1])))
                ex.requestMethod == "PUT" && parts.size == 2 -> {
                    val body = JSONObjectUtils.parse(ex.requestBody.readAllBytes().decodeToString())
                    val p = profiles[parts[1]]
                    if (p == null || body.keys != setOf("enabled")) {
                        ex.reply(400, "{}")
                    } else {
                        p["enabled"] = body["enabled"]
                        ex.reply(204, "")
                    }
                }
                else -> ex.reply(404, "{}")
            }
        }
        server.start()
    }

    fun reset() {
        calls.clear()
        down = false
        members.clear()
        profiles.clear()
        directRoles.clear()
        groups.clear()
        listOf("ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE").forEach {
            groups["dashboard-${it.lowercase()}"] = java.util.UUID.randomUUID().toString()
        }
    }

    fun groupsOf(user: String): Set<String> = members[user].orEmpty().map { id -> groups.entries.first { it.value == id }.key }.toSet()

    companion object {
        const val SECRET = "keycloak-admin-test-secret"
    }
}

/**
 * The bank's SIEM: a syslog-over-TLS listener (RFC 5425) with a certificate keytool makes now for
 * 127.0.0.1. It splits octet-counted frames and keeps every message; while [down] it drops each
 * connection before the handshake.
 */
class FakeSiem {
    private val dir: File = Files.createTempDirectory("siem").toFile()
    private val pass = java.util.UUID.randomUUID().toString()
    val caFile = File(dir, "ca.pem")
    val messages = CopyOnWriteArrayList<String>()

    @Volatile var down = false
    private val server: javax.net.ssl.SSLServerSocket
    val address: String

    init {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val store = File(dir, "siem.p12").path
        fun run(vararg args: String) {
            val p = ProcessBuilder(keytool, *args).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "keytool: $out" }
        }
        run(
            "-genkeypair", "-alias", "siem", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=siem.test",
            "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-keystore", store, "-storepass", pass,
        )
        run("-exportcert", "-rfc", "-alias", "siem", "-keystore", store, "-storepass", pass, "-file", caFile.path)
        val ks = java.security.KeyStore.getInstance("PKCS12").apply { File(store).inputStream().use { load(it, pass.toCharArray()) } }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, pass.toCharArray())
        val ctx = javax.net.ssl.SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server =
            ctx.serverSocketFactory.createServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1")) as javax.net.ssl.SSLServerSocket
        address = "127.0.0.1:${server.localPort}"
        Thread {
            while (!server.isClosed) {
                val s = runCatching { server.accept() }.getOrNull() ?: continue
                if (down) {
                    runCatching { s.setSoLinger(true, 0) }
                    s.close()
                    continue
                }
                Thread { runCatching { s.use { read(it.getInputStream()) } } }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true }.start()
    }

    private fun read(input: java.io.InputStream) {
        val data = java.io.DataInputStream(java.io.BufferedInputStream(input))
        while (true) {
            val len = StringBuilder()
            while (true) {
                val c = data.read()
                if (c < 0) return
                if (c == ' '.code) break
                len.append(c.toChar())
            }
            val bytes = ByteArray(len.toString().toInt())
            data.readFully(bytes)
            messages += bytes.decodeToString()
        }
    }
}
