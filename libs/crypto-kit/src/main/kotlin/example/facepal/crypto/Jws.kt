package example.facepal.crypto

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import com.nimbusds.jose.jwk.KeyUse
import com.nimbusds.jose.util.Base64URL
import java.security.PrivateKey
import java.security.Provider
import java.security.interfaces.ECPublicKey

/** Signs compact JWS with ES256. FacePal's own keys sit behind PKCS#11 ([Pkcs11Token]). */
interface JwsSigner {
    val keyId: String

    /** The public half, as published in the JWKS. Never carries a private part. */
    val publicJwk: ECKey

    /** A compact JWS with header `{"alg":"ES256","kid":<keyId>,"typ":<type>}` over [payloadJson]. */
    fun sign(type: String, payloadJson: String): String
}

/**
 * ES256 with a private key the caller cannot read: a PKCS#11 handle in production and locally,
 * or a key generated in memory by a test. Nimbus converts the DER signature to the 64-byte R||S
 * form that JWS requires.
 */
class EcJwsSigner(
    override val keyId: String,
    private val privateKey: PrivateKey,
    publicKey: ECPublicKey,
    private val provider: Provider? = null,
) : JwsSigner {
    init {
        require(Curve.forECParameterSpec(publicKey.params) == Curve.P_256) { "only P-256 keys sign ES256" }
        require(keyId.isNotBlank()) { "key ID is required" }
    }

    override val publicJwk: ECKey =
        ECKey
            .Builder(Curve.P_256, publicKey)
            .keyID(keyId)
            .keyUse(KeyUse.SIGNATURE)
            .algorithm(JWSAlgorithm.ES256)
            .build()

    override fun sign(type: String, payloadJson: String): String {
        val header = JWSHeader.Builder(JWSAlgorithm.ES256).keyID(keyId).type(JOSEObjectType(type)).build()
        val jws = JWSObject(header, Payload(payloadJson))
        val signer = ECDSASigner(privateKey, Curve.P_256)
        provider?.let { signer.jcaContext.provider = it }
        jws.sign(signer)
        return jws.serialize()
    }
}

class JwsFormatException(message: String) : RuntimeException(message)

/**
 * A compact JWS read strictly, before any key is looked up: three base64url parts, a header with
 * exactly `alg` = ES256, `kid` and the expected `typ`, nothing else (no `jwk`, `jku`, `x5c` or
 * `crit` that could point the verifier at another key), and a 64-byte signature.
 */
class StrictJws private constructor(val keyId: String, val payload: ByteArray, private val jws: JWSObject) {
    /** True only for a valid ES256 signature by [publicKey], which must be a P-256 key. */
    fun isSignedBy(publicKey: ECPublicKey): Boolean {
        if (Curve.forECParameterSpec(publicKey.params) != Curve.P_256) return false
        return try {
            jws.verify(ECDSAVerifier(publicKey))
        } catch (e: Exception) {
            false
        }
    }

    companion object {
        private val PART = Regex("^[A-Za-z0-9_-]*$")
        private val ALLOWED_HEADER = setOf("alg", "kid", "typ")

        fun parse(compact: String, expectedType: String, maxLength: Int = 8192): StrictJws {
            if (compact.length > maxLength) throw JwsFormatException("too long")
            val parts = compact.split('.')
            if (parts.size != 3) throw JwsFormatException("not a compact JWS")
            if (parts.any { it.isEmpty() || !PART.matches(it) }) throw JwsFormatException("not base64url")
            // Canonical base64url only: otherwise the last character of a part has spellings
            // that decode to the same bytes, and one signature would travel as several strings.
            if (parts.any { Base64URL.encode(Base64URL(it).decode()).toString() != it }) throw JwsFormatException("not canonical base64url")
            val jws =
                try {
                    JWSObject.parse(compact)
                } catch (e: Exception) {
                    throw JwsFormatException("unreadable")
                }
            val header = jws.header
            val names = header.toJSONObject().keys
            if (names != ALLOWED_HEADER) throw JwsFormatException("header must hold exactly alg, kid and typ")
            if (header.algorithm != JWSAlgorithm.ES256) throw JwsFormatException("alg must be ES256")
            if (header.type?.type != expectedType) throw JwsFormatException("typ must be $expectedType")
            val kid = header.keyID
            if (kid.isNullOrBlank() || kid.length > 80) throw JwsFormatException("kid missing")
            // Each member exactly once: a duplicate could be read differently by another parser.
            val text = Base64URL(parts[0]).decodeToString()
            if (ALLOWED_HEADER.any { Regex("\"" + it + "\"\\s*:").findAll(text).count() != 1 }) {
                throw JwsFormatException("duplicate header member")
            }
            if (Base64URL(parts[2]).decode().size != 64) throw JwsFormatException("signature must be 64 bytes")
            return StrictJws(kid, Base64URL(parts[1]).decode(), jws)
        }
    }
}
