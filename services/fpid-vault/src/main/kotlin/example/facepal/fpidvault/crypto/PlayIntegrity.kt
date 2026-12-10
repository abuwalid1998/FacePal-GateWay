package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.AESDecrypter
import com.nimbusds.jose.crypto.ECDSAVerifier
import java.security.interfaces.ECPublicKey
import java.time.Duration
import java.time.Instant
import java.util.Base64
import javax.crypto.spec.SecretKeySpec

/**
 * A Play Integrity verdict, decrypted and verified on FacePal's side with the app's response
 * keys from the Play Console (ADR-0020), so no call to Google sits on the enrolment path.
 *
 * The token is a JWE (A256KW, A256GCM) around a JWS (ES256). The verdict must be for the bank's
 * app, recognised by Play, on a device that meets device integrity, recent, and carry the nonce
 * that binds it to the device key and its key attestation.
 */
class PlayIntegrity(private val mapper: ObjectMapper = ObjectMapper()) {
    /** The app's response keys, rendered from Vault (never in config or code). */
    data class Keys(val decryption: ByteArray, val verification: ECPublicKey)

    data class App(val packageName: String, val signingCertSha256: Set<String>)

    fun verify(token: String, keys: Keys, app: App, expectedNonce: String, now: Instant, maxAge: Duration = MAX_AGE) {
        val payload = decrypt(token, keys)
        val details = payload.path("requestDetails")
        if (details.path("requestPackageName").asText() != app.packageName) refuse("the verdict is for another app")
        if (!constantTimeEquals(details.path("nonce").asText(), expectedNonce)) refuse("the verdict does not vouch for this key")
        val issued = details.path("timestampMillis").asText().toLongOrNull()?.let(Instant::ofEpochMilli)
            ?: refuse("the verdict has no time")
        if (issued.isAfter(now.plus(SKEW)) || issued.isBefore(now.minus(maxAge))) refuse("the verdict is too old")

        val appIntegrity = payload.path("appIntegrity")
        if (appIntegrity.path("appRecognitionVerdict").asText() != "PLAY_RECOGNIZED") refuse("the app is not the one Play distributes")
        if (appIntegrity.path("packageName").asText() != app.packageName) refuse("the verdict is for another app")
        val allowed = app.signingCertSha256.map { normalise(it) }.toSet()
        val certs = appIntegrity.path("certificateSha256Digest").map { normalise(it.asText()) }
        if (certs.isEmpty() || certs.any { it !in allowed }) refuse("the app is not signed with the bank's certificate")

        val device = payload.path("deviceIntegrity").path("deviceRecognitionVerdict").map(JsonNode::asText)
        if ("MEETS_DEVICE_INTEGRITY" !in device && "MEETS_STRONG_INTEGRITY" !in device) {
            refuse("the device does not meet Play's device integrity")
        }
    }

    private fun decrypt(token: String, keys: Keys): JsonNode {
        val inner =
            try {
                val jwe = JWEObject.parse(token)
                if (jwe.header.algorithm != JWEAlgorithm.A256KW) refuse("the verdict is not wrapped as Play wraps it")
                jwe.decrypt(AESDecrypter(SecretKeySpec(keys.decryption, "AES")))
                jwe.payload.toString()
            } catch (e: AttestationRefused) {
                throw e
            } catch (e: Exception) {
                refuse("the verdict cannot be decrypted with the bank app's key")
            }
        return try {
            val jws = JWSObject.parse(inner)
            if (jws.header.algorithm != JWSAlgorithm.ES256) refuse("the verdict is not signed as Play signs it")
            if (!jws.verify(ECDSAVerifier(keys.verification))) refuse("the verdict's signature does not verify")
            mapper.readTree(jws.payload.toString())
        } catch (e: AttestationRefused) {
            throw e
        } catch (e: Exception) {
            refuse("the verdict's signature does not verify")
        }
    }

    companion object {
        val MAX_AGE: Duration = Duration.ofMinutes(10)
        private val SKEW: Duration = Duration.ofMinutes(1)

        /** Play writes certificate digests as base64url SHA-256; tenant files use hex. Compare as hex. */
        fun normalise(digest: String): String {
            val d = digest.trim().replace(":", "")
            return if (d.length == 64 && d.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
                d.lowercase()
            } else {
                runCatching { java.util.HexFormat.of().formatHex(Base64.getUrlDecoder().decode(d.trimEnd('='))) }.getOrDefault("invalid:$d")
            }
        }
    }
}

internal fun constantTimeEquals(a: String, b: String) = java.security.MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
