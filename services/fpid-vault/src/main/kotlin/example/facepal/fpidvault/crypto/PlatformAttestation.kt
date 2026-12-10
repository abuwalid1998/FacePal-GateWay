package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.fpidvault.enrolment.AttestationResult
import example.facepal.fpidvault.enrolment.AttestationVerifier
import example.facepal.fpidvault.tenants.Tenant
import org.slf4j.LoggerFactory
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Clock
import java.util.Base64

/**
 * The enrolment attestation check from stage P (ADR-0020). Each platform's token is
 * base64url JSON, written by the SDK:
 *
 * - `play_integrity`: `{"key_attestation": [<base64 DER>, ...leaf first], "integrity_token": "<Play Integrity token>"}`.
 *   The key attestation challenge is 32 random bytes `c` the SDK chose; the Play Integrity nonce
 *   must be `base64url(SHA-256("facepal-enrol-v1." + keyId + "." + base64url(c)))`, so Google's
 *   fresh, signed verdict names both the key and its hardware attestation.
 * - `app_attest`: `{"key_id": <base64 App Attest key ID>, "attestation": <base64 CBOR>}` with
 *   `clientDataHash = SHA-256("facepal-enrol-v1." + keyId)`.
 * - `sandbox`: `"sandbox." + keyId`, only for synthetic banks and only where [allowSandbox] is on
 *   (never in production configuration).
 *
 * Anything unexpected is a refusal; a bank without its app identities configured cannot enrol
 * with that platform.
 */
class PlatformAttestation(
    private val android: AndroidKeyAttestation?,
    private val playIntegrity: PlayIntegrity,
    private val integrityKeys: IntegrityKeys,
    private val appAttest: AppAttest?,
    private val allowSandbox: Boolean,
    private val clock: Clock,
    private val mapper: ObjectMapper = ObjectMapper(),
) : AttestationVerifier {
    private val log = LoggerFactory.getLogger(PlatformAttestation::class.java)

    override fun verify(type: String, token: String, keyId: String, tenant: Tenant): AttestationResult = try {
        when (type) {
            "sandbox" -> sandbox(token, keyId, tenant)
            "play_integrity" -> android(token, keyId, tenant)
            "app_attest" -> apple(token, keyId, tenant)
            else -> AttestationResult.Refused("ATTESTATION_FAILED", "unknown attestation type")
        }
    } catch (e: AttestationRefused) {
        // The reason, never the token: it identifies the device.
        log.info("attestation refused type={} tenant={} code={} reason={}", type, tenant.id, e.code, e.message)
        AttestationResult.Refused(e.code, e.message ?: "attestation refused")
    }

    private fun sandbox(token: String, keyId: String, tenant: Tenant): AttestationResult {
        if (!allowSandbox || !tenant.synthetic) refuse("sandbox attestation is for sandbox banks only", "ATTESTATION_NOT_ALLOWED")
        if (!constantTimeEquals(token, "sandbox.$keyId")) refuse("the attestation does not vouch for this key")
        return AttestationResult.Passed("sandbox", null)
    }

    private fun android(token: String, keyId: String, tenant: Tenant): AttestationResult {
        val verifier = android ?: refuse("Android attestation is not configured", "ATTESTATION_UNSUPPORTED")
        val app = tenant.android ?: refuse("this bank has no Android app registered", "ATTESTATION_NOT_ALLOWED")
        val keys = integrityKeys.forTenant(tenant.id) ?: refuse("this bank's Play Integrity keys are missing", "ATTESTATION_UNSUPPORTED")
        val body = json(token)
        val chain = body.path("key_attestation").map { cert(it.asText()) }
        val integrity = body.path("integrity_token").asText().ifEmpty { refuse("the Play Integrity verdict is missing") }

        val now = clock.instant()
        val attested = verifier.verify(chain, AndroidKeyAttestation.App(app.packageName, app.signingCertSha256), now)
        val leafKid = com.nimbusds.jose.jwk.ECKey.Builder(
            com.nimbusds.jose.jwk.Curve.P_256,
            attested.leafKey as java.security.interfaces.ECPublicKey,
        ).build().computeThumbprint().toString()
        if (!constantTimeEquals(leafKid, keyId)) refuse("the key attestation is for another key")
        if (attested.challenge.size !in 16..64) refuse("the key attestation challenge has the wrong length")

        playIntegrity.verify(
            integrity,
            keys,
            PlayIntegrity.App(app.packageName, app.signingCertSha256),
            androidNonce(keyId, attested.challenge),
            now,
        )
        return AttestationResult.Passed("play_integrity", attested.keyStorage)
    }

    private fun apple(token: String, keyId: String, tenant: Tenant): AttestationResult {
        val verifier = appAttest ?: refuse("App Attest is not configured", "ATTESTATION_UNSUPPORTED")
        val app = tenant.ios ?: refuse("this bank has no iOS app registered", "ATTESTATION_NOT_ALLOWED")
        val body = json(token)
        val appKeyId = b64(body.path("key_id").asText())
        val attestation = b64(body.path("attestation").asText())
        verifier.verify(
            attestation,
            appKeyId,
            iosClientDataHash(keyId),
            AppAttest.App(app.appId, app.allowDevelopment && tenant.synthetic),
            clock.instant(),
        )
        return AttestationResult.Passed("app_attest", "secure_enclave")
    }

    private fun json(token: String) = try {
        if (token.length > 16384) refuse("the attestation is too large")
        mapper.readTree(Base64.getUrlDecoder().decode(token.trimEnd('=')))
    } catch (e: AttestationRefused) {
        throw e
    } catch (e: Exception) {
        refuse("the attestation token cannot be read")
    }

    private fun b64(s: String): ByteArray = try {
        Base64.getDecoder().decode(s)
    } catch (e: Exception) {
        refuse("the attestation token cannot be read")
    }

    private fun cert(s: String): X509Certificate = try {
        CertificateFactory.getInstance("X.509").generateCertificate(b64(s).inputStream()) as X509Certificate
    } catch (e: AttestationRefused) {
        throw e
    } catch (e: Exception) {
        refuse("a certificate in the key attestation cannot be read")
    }

    companion object {
        const val BINDING = "facepal-enrol-v1."

        /** The Play Integrity nonce the SDK requests for key [keyId] attested with [challenge]. */
        fun androidNonce(keyId: String, challenge: ByteArray): String {
            val c = Base64.getUrlEncoder().withoutPadding().encodeToString(challenge)
            return Base64.getUrlEncoder().withoutPadding().encodeToString(sha256("$BINDING$keyId.$c"))
        }

        /** The `clientDataHash` the SDK passes to App Attest for key [keyId]. */
        fun iosClientDataHash(keyId: String): ByteArray = sha256("$BINDING$keyId")

        private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
    }
}

/** Each bank app's Play Integrity response keys (decryption and verification), from Vault. */
fun interface IntegrityKeys {
    fun forTenant(tenantId: String): PlayIntegrity.Keys?
}
