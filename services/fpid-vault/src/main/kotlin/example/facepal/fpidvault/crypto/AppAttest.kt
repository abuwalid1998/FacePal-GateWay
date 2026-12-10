package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1TaggedObject
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date

/**
 * Apple App Attest (ADR-0020). The attestation proves that the bank's genuine app, on a genuine
 * Apple device, created an App Attest key and asked Apple to vouch for `clientDataHash`. The SDK
 * puts the device signing key's thumbprint in that hash, so the attestation names the key the
 * Secure Enclave holds; only the genuine app can ask, and the genuine app makes keys only in the
 * Secure Enclave.
 *
 * Steps follow Apple's "Validating apps that connect to your server"; every step fails closed.
 */
class AppAttest(private val root: PublicKey, private val cbor: CBORMapper = CBORMapper()) {
    /** `<team ID>.<bundle ID>`; [allowDevelopment] accepts the development environment (sandbox banks only). */
    data class App(val appId: String, val allowDevelopment: Boolean)

    fun verify(attestationObject: ByteArray, appAttestKeyId: ByteArray, clientDataHash: ByteArray, app: App, now: Instant) {
        val obj: JsonNode =
            try {
                cbor.readTree(attestationObject)
            } catch (e: Exception) {
                refuse("the attestation object cannot be read")
            }
        if (obj.path("fmt").asText() != "apple-appattest") refuse("the attestation is not an App Attest object")
        val x5c = obj.path("attStmt").path("x5c")
        if (!x5c.isArray || x5c.size() != 2) refuse("the attestation must carry the credential and intermediate certificates")
        val certs = x5c.map { cert(it.binaryValue()) }
        val authData = obj.path("authData").takeIf { it.isBinary }?.binaryValue() ?: refuse("the attestation has no authenticator data")

        // 1. The chain ends at Apple's App Attestation root.
        val at = Date.from(now)
        val issuers = listOf(certs[1].publicKey, root)
        certs.forEachIndexed { i, c ->
            try {
                c.checkValidity(at)
                c.verify(issuers[i])
            } catch (e: Exception) {
                refuse("the attestation chain does not end at Apple's App Attestation root")
            }
        }
        val credCert = certs[0]

        // 2-4. The nonce in the credential certificate is SHA-256(authData || clientDataHash).
        val nonce = sha256(authData + clientDataHash)
        val ext = credCert.getExtensionValue(NONCE_OID) ?: refuse("the credential certificate has no nonce")
        val certNonce =
            try {
                val seq = ASN1Sequence.getInstance(ASN1OctetString.getInstance(ext).octets)
                val tagged = ASN1TaggedObject.getInstance(seq.getObjectAt(0))
                if (tagged.tagNo != 1) refuse("the credential certificate's nonce is malformed")
                ASN1OctetString.getInstance(tagged.explicitBaseObject).octets
            } catch (e: AttestationRefused) {
                throw e
            } catch (e: Exception) {
                refuse("the credential certificate's nonce is malformed")
            }
        if (!MessageDigest.isEqual(nonce, certNonce)) refuse("the attestation does not vouch for this key")

        // 5. The App Attest key ID is SHA-256 of the credential's public key point.
        val point = SubjectPublicKeyInfo.getInstance(credCert.publicKey.encoded).publicKeyData.bytes
        if (!MessageDigest.isEqual(sha256(point), appAttestKeyId)) refuse("the attestation is for another App Attest key")

        // 6-9. Authenticator data: the app, a fresh counter, the environment and the credential ID.
        if (authData.size < 55) refuse("the authenticator data is too short")
        val buf = ByteBuffer.wrap(authData)
        val rpIdHash = ByteArray(32).also { buf.get(it) }
        buf.get() // flags
        val counter = buf.int
        val aaguid = ByteArray(16).also { buf.get(it) }
        val credIdLen = buf.short.toInt() and 0xffff
        if (buf.remaining() < credIdLen) refuse("the authenticator data is truncated")
        val credId = ByteArray(credIdLen).also { buf.get(it) }

        if (!MessageDigest.isEqual(rpIdHash, sha256(app.appId.toByteArray()))) refuse("the attestation is for another app")
        if (counter != 0) refuse("the attestation is not a first attestation")
        val production = aaguid.contentEquals(PRODUCTION)
        val development = aaguid.contentEquals(DEVELOPMENT)
        if (!production &&
            !(development && app.allowDevelopment)
        ) {
            refuse("the attestation comes from an environment this bank does not allow")
        }
        if (!MessageDigest.isEqual(credId, appAttestKeyId)) refuse("the credential ID is not the App Attest key")
    }

    private fun cert(der: ByteArray): X509Certificate = try {
        CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
    } catch (e: Exception) {
        refuse("a certificate in the attestation cannot be read")
    }

    companion object {
        const val NONCE_OID = "1.2.840.113635.100.8.2"
        val PRODUCTION = "appattest".toByteArray() + ByteArray(7)
        val DEVELOPMENT = "appattestdevelop".toByteArray()

        fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
    }
}
