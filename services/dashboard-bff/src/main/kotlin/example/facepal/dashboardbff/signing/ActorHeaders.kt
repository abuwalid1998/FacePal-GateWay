package example.facepal.dashboardbff.signing

import com.nimbusds.jose.util.Base64URL
import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.crypto.VaultUnavailable
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** Compact ES256 JWS whose private key never leaves the signer. */
interface Signer {
    /** A compact JWS of type [type] over [payloadJson], with the signing key's ID in `kid`. */
    fun sign(type: String, payloadJson: String): String

    /** Every public key by ID, for the gateway's `dashboard.actor_keys` (tenant file). */
    fun publicKeys(): Map<String, ECPublicKey>
}

/**
 * ES256 through Vault Transit (ADR-0026): key `dashboard-bff`, type ecdsa-p256, not exportable.
 * The header names the key version (`kid` = `<key>-v<n>`) and Transit signs that version, with
 * `marshaling_algorithm=jws` so the signature is the 64-byte R||S that JWS needs. Vault's error
 * text is never passed on.
 */
class TransitJwsSigner(
    address: String,
    private val tokenFile: String,
    private val key: String,
    private val mount: String = "transit",
    private val timeout: Duration = Duration.ofSeconds(2),
    private val clock: Clock = Clock.systemUTC(),
) : Signer {
    private val base = address.trimEnd('/')
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()

    @Volatile private var latest: Pair<Int, Instant>? = null

    init {
        require(NAME.matches(key) && NAME.matches(mount)) { "transit key and mount are plain names" }
    }

    override fun sign(type: String, payloadJson: String): String {
        val version = latestVersion()
        val header = JSONObjectUtils.toJSONString(linkedMapOf("alg" to "ES256", "kid" to "$key-v$version", "typ" to type))
        val input = Base64URL.encode(header).toString() + "." + Base64URL.encode(payloadJson).toString()
        val data =
            call(
                "POST",
                "sign/$key",
                mapOf(
                    "input" to Base64.getEncoder().encodeToString(input.toByteArray(Charsets.US_ASCII)),
                    "key_version" to version,
                    "hash_algorithm" to "sha2-256",
                    "marshaling_algorithm" to "jws",
                ),
            )
        val signature = data["signature"] as? String ?: throw VaultUnavailable("Vault Transit sign returned no signature")
        val prefix = "vault:v$version:"
        if (!signature.startsWith(prefix)) throw VaultUnavailable("Vault Transit signed with another key version")
        return input + "." + signature.removePrefix(prefix)
    }

    override fun publicKeys(): Map<String, ECPublicKey> {
        @Suppress("UNCHECKED_CAST")
        val keys = call("GET", "keys/$key", null)["keys"] as? Map<String, Any?> ?: throw VaultUnavailable("no keys")
        val factory = KeyFactory.getInstance("EC")
        return keys.mapNotNull { (v, info) ->
            @Suppress("UNCHECKED_CAST")
            val pem = (info as? Map<String, Any?>)?.get("public_key") as? String ?: return@mapNotNull null
            val der = Base64.getMimeDecoder().decode(pem.replace(Regex("-----[A-Z ]+-----"), ""))
            "$key-v$v" to factory.generatePublic(X509EncodedKeySpec(der)) as ECPublicKey
        }.toMap()
    }

    /** The newest key version, read again at most once a minute so a rotation takes effect soon. */
    private fun latestVersion(): Int {
        val now = clock.instant()
        latest?.let { (v, at) -> if (at.plusSeconds(60).isAfter(now)) return v }
        val v = (call("GET", "keys/$key", null)["latest_version"] as? Number)?.toInt() ?: throw VaultUnavailable("no key version")
        latest = v to now
        return v
    }

    private fun call(method: String, path: String, body: Map<String, Any>?): Map<String, Any?> {
        val builder =
            HttpRequest
                .newBuilder(URI.create("$base/v1/$mount/$path"))
                .timeout(timeout)
                .header("X-Vault-Token", File(tokenFile).readText().trim())
        val request =
            if (body == null) {
                builder.GET().build()
            } else {
                builder.header(
                    "Content-Type",
                    "application/json",
                ).POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(body))).build()
            }
        val response =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: java.io.IOException) {
                throw VaultUnavailable("Vault Transit: ${e.javaClass.simpleName}")
            }
        if (response.statusCode() !in 200..299) throw VaultUnavailable("Vault Transit answered ${response.statusCode()}")
        @Suppress("UNCHECKED_CAST")
        return JSONObjectUtils.parse(response.body())["data"] as? Map<String, Any?>
            ?: throw VaultUnavailable("Vault Transit returned no data")
    }

    companion object {
        private val NAME = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
    }
}

/**
 * The signed headers the gateway reads (gateway-v1 `X-FacePal-Actor` and `X-FacePal-Checker`;
 * claims in ADR-0026). Both live 60 seconds and carry a unique `jti`, so the gateway can refuse
 * a replay. The checker header binds the approval to one action ID and the exact request body. `base` is the standard role
 * the acting role derives from (the role itself for the eleven standard roles).
 */
class ActorHeaders(private val signer: Signer, private val tenant: String, private val clock: Clock) {
    private val random = SecureRandom()

    fun actor(userId: String, role: String, base: String, operation: String): String =
        signer.sign(ACTOR_TYPE, JSONObjectUtils.toJSONString(claims(userId, role, base, operation)))

    fun checker(userId: String, role: String, base: String, operation: String, actionId: String, body: ByteArray): String = signer.sign(
        CHECKER_TYPE,
        JSONObjectUtils.toJSONString(claims(userId, role, base, operation) + mapOf("action" to actionId, "req" to sha256(body))),
    )

    fun publicKeys() = signer.publicKeys()

    private fun claims(userId: String, role: String, base: String, operation: String): Map<String, Any> {
        val now = clock.instant().epochSecond
        return linkedMapOf(
            "iss" to "dashboard:$tenant",
            "aud" to AUDIENCE,
            "sub" to userId,
            "role" to role,
            "base" to base,
            "tenant" to tenant,
            "op" to operation,
            "iat" to now,
            "exp" to now + LIFETIME_SECONDS,
            "jti" to ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) },
        )
    }

    companion object {
        const val ACTOR_TYPE = "facepal-actor+jwt"
        const val CHECKER_TYPE = "facepal-checker+jwt"
        const val AUDIENCE = "facepal-gateway"
        const val LIFETIME_SECONDS = 60L

        fun sha256(body: ByteArray): String = Base64URL.encode(MessageDigest.getInstance("SHA-256").digest(body)).toString()
    }
}
