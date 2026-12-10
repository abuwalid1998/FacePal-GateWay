package example.facepal.sdk.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.security.interfaces.ECPublicKey

/**
 * A compact JWS read strictly: exactly three parts, `alg` ES256, the expected `typ`, no `crit`,
 * a 64-byte signature. Anything else is refused before a key is even looked up.
 */
class Jws private constructor(
    val header: JsonObject,
    val payload: JsonObject,
    private val signingInput: ByteArray,
    private val signature: ByteArray,
) {
    val kid: String? get() = header.str("kid")

    fun isSignedBy(key: ECPublicKey): Boolean = Es256.verify(key, signingInput, signature)

    companion object {
        fun parse(compact: String, expectedType: String): Jws {
            require(compact.length <= 16384) { "JWS too large" }
            val parts = compact.split('.')
            require(parts.size == 3) { "not a compact JWS" }
            val header = JSON.parseToJsonElement(String(B64.decodeUrl(parts[0]), Charsets.UTF_8)).jsonObject
            require(header.str("alg") == "ES256") { "alg must be ES256" }
            require(header.str("typ") == expectedType) { "typ must be $expectedType" }
            require(!header.containsKey("crit")) { "crit is not supported" }
            val payload = JSON.parseToJsonElement(String(B64.decodeUrl(parts[1]), Charsets.UTF_8)).jsonObject
            val sig = B64.decodeUrl(parts[2])
            require(sig.size == 64) { "signature must be 64 bytes" }
            return Jws(header, payload, "${parts[0]}.${parts[1]}".toByteArray(Charsets.US_ASCII), sig)
        }

        /** Signs [payload] (JSON text) as a compact JWS with [key]; the header order is fixed. */
        fun sign(type: String, payload: String, key: DeviceKey): String {
            val header = """{"alg":"ES256","kid":"${key.keyId}","typ":"$type"}"""
            val input = B64.url(header) + "." + B64.url(payload)
            val sig = key.sign(input.toByteArray(Charsets.US_ASCII))
            check(sig.size == 64) { "device keys sign raw r||s" }
            return input + "." + B64.url(sig)
        }
    }
}

/** FacePal's published keys (`GET /.well-known/jwks.json`): links, settings and instructions. */
class Jwks(private val keys: Map<String, ECPublicKey>) {
    fun key(kid: String?): ECPublicKey? = kid?.let { keys[it] }

    val ids: Set<String> get() = keys.keys

    companion object {
        fun parse(json: String): Jwks {
            val root = JSON.parseToJsonElement(json).jsonObject
            val list = root["keys"] as? kotlinx.serialization.json.JsonArray ?: throw IllegalArgumentException("no keys")
            val keys = list.mapNotNull { el ->
                val k = el.jsonObject
                if (k.containsKey("d")) throw IllegalArgumentException("a private key was published")
                if (k.str("kty") != "EC" || k.str("crv") != "P-256") return@mapNotNull null
                val kid = k.str("kid") ?: return@mapNotNull null
                kid to Es256.publicKey(k.str("x") ?: return@mapNotNull null, k.str("y") ?: return@mapNotNull null)
            }.toMap()
            return Jwks(keys)
        }
    }
}
