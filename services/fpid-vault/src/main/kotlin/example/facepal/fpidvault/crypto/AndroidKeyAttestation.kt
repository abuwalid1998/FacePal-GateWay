package example.facepal.fpidvault.crypto

import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.ASN1Set
import org.bouncycastle.asn1.ASN1TaggedObject
import java.security.PublicKey
import java.security.cert.X509Certificate
import java.time.Instant
import java.util.Date
import java.util.HexFormat

/**
 * Android Key Attestation (ADR-0020): the certificate chain the Android Keystore returns for a
 * key it generated. The chain must end at one of Google's hardware attestation roots, the leaf
 * must hold the enrolled key, and the leaf's key description must say the key was generated
 * inside a TEE or StrongBox of a locked, verified-boot device by the bank's own app.
 *
 * Every check fails closed: an extension that cannot be parsed is a refusal, never a pass.
 */
class AndroidKeyAttestation(private val roots: List<PublicKey>, private val revoked: RevocationList) {
    data class Verified(val challenge: ByteArray, val keyStorage: String, val leafKey: PublicKey)

    /** The bank's app as the key description names it: package and signing certificate digests. */
    data class App(val packageName: String, val signingCertSha256: Set<String>)

    fun verify(chain: List<X509Certificate>, app: App, now: Instant): Verified {
        if (chain.size < 2 || chain.size > 8) refuse("the attestation chain must hold 2 to 8 certificates")
        val at = Date.from(now)
        for (i in chain.indices) {
            val cert = chain[i]
            try {
                cert.checkValidity(at)
            } catch (e: Exception) {
                refuse("certificate ${i + 1} of the chain is outside its validity")
            }
            val issuerKey = if (i + 1 < chain.size) chain[i + 1].publicKey else cert.publicKey
            try {
                cert.verify(issuerKey)
            } catch (e: Exception) {
                refuse("certificate ${i + 1} of the chain is not signed by the next one")
            }
            if (revoked.isRevoked(cert.serialNumber.toString(16))) refuse("a certificate in the chain is revoked")
        }
        val root = chain.last().publicKey
        if (roots.none { it.encoded.contentEquals(root.encoded) }) refuse("the chain does not end at a Google attestation root")

        val leaf = chain.first()
        val ext = leaf.getExtensionValue(KEY_DESCRIPTION_OID) ?: refuse("the leaf has no key description")
        val description = parse { ASN1Sequence.getInstance(ASN1OctetString.getInstance(ext).octets) }
        return check(description, app, leaf.publicKey)
    }

    private fun check(d: ASN1Sequence, app: App, leafKey: PublicKey): Verified {
        if (d.size() < 8) refuse("the key description is incomplete")
        val attestationLevel = parse { ASN1Enumerated.getInstance(d.getObjectAt(1)).value.toInt() }
        val keyMintLevel = parse { ASN1Enumerated.getInstance(d.getObjectAt(3)).value.toInt() }
        val challenge = parse { ASN1OctetString.getInstance(d.getObjectAt(4)).octets }
        val software = tags(d.getObjectAt(6))
        val hardware = tags(d.getObjectAt(7))

        if (attestationLevel !in HARDWARE || keyMintLevel !in HARDWARE) refuse("the key is not held in secure hardware")
        // Properties the hardware enforces must come from the hardware list, never the software one.
        if (int(hardware[TAG_ORIGIN]) != ORIGIN_GENERATED) refuse("the key was imported, not generated in hardware")
        if (int(hardware[TAG_ALGORITHM]) != ALGORITHM_EC) refuse("the key is not an EC key")
        if (int(hardware[TAG_EC_CURVE]) != CURVE_P256) refuse("the key is not on P-256")
        if (PURPOSE_SIGN !in ints(hardware[TAG_PURPOSE])) refuse("the key is not a signing key")
        if (ints(hardware[TAG_PURPOSE]).any { it != PURPOSE_SIGN && it != PURPOSE_VERIFY }) refuse("the key has purposes beyond signing")

        val rot = hardware[TAG_ROOT_OF_TRUST] ?: refuse("the attestation has no root of trust")
        val rotSeq = parse { ASN1Sequence.getInstance(rot) }
        val locked = parse { ASN1Boolean.getInstance(rotSeq.getObjectAt(1)).isTrue }
        val bootState = parse { ASN1Enumerated.getInstance(rotSeq.getObjectAt(2)).value.toInt() }
        if (!locked || bootState != BOOT_VERIFIED) refuse("the device's bootloader is unlocked or its boot is not verified")

        // Android puts the application ID in the software list; it is signed by the hardware all the same.
        val appId = hardware[TAG_APPLICATION_ID] ?: software[TAG_APPLICATION_ID] ?: refuse("the attestation does not name the app")
        checkApp(parse { ASN1OctetString.getInstance(appId).octets }, app)

        val storage = if (attestationLevel == LEVEL_STRONGBOX) "strongbox" else "tee"
        return Verified(challenge, storage, leafKey)
    }

    private fun checkApp(encoded: ByteArray, app: App) {
        val seq = parse { ASN1Sequence.getInstance(encoded) }
        val packages =
            parse {
                ASN1Set.getInstance(seq.getObjectAt(0)).map {
                    String(ASN1OctetString.getInstance(ASN1Sequence.getInstance(it).getObjectAt(0)).octets, Charsets.UTF_8)
                }
            }
        val digests =
            parse {
                ASN1Set.getInstance(seq.getObjectAt(1)).map { HexFormat.of().formatHex(ASN1OctetString.getInstance(it).octets) }
            }
        // A shared user ID lists several packages; FacePal accepts only the bank's app alone.
        if (packages != listOf(app.packageName)) refuse("the key belongs to another app")
        val allowed = app.signingCertSha256.map { it.lowercase().replace(":", "") }.toSet()
        if (digests.isEmpty() || digests.any { it !in allowed }) refuse("the app is not signed with the bank's certificate")
    }

    private fun tags(list: ASN1Encodable): Map<Int, ASN1Primitive> = parse {
        ASN1Sequence.getInstance(list).associate { e ->
            val t = ASN1TaggedObject.getInstance(e)
            t.tagNo to t.explicitBaseObject.toASN1Primitive()
        }
    }

    private fun int(p: ASN1Primitive?): Int? = p?.let { parse { ASN1Integer.getInstance(it).intValueExact() } }

    private fun ints(p: ASN1Primitive?): List<Int> =
        p?.let { parse { ASN1Set.getInstance(it).map { i -> ASN1Integer.getInstance(i).intValueExact() } } }
            ?: emptyList()

    private inline fun <T> parse(block: () -> T): T = try {
        block()
    } catch (e: AttestationRefused) {
        throw e
    } catch (e: Exception) {
        refuse("the key description cannot be read")
    }

    companion object {
        const val KEY_DESCRIPTION_OID = "1.3.6.1.4.1.11129.2.1.17"
        private const val LEVEL_TEE = 1
        private const val LEVEL_STRONGBOX = 2
        private val HARDWARE = setOf(LEVEL_TEE, LEVEL_STRONGBOX)
        const val TAG_PURPOSE = 1
        const val TAG_ALGORITHM = 2
        const val TAG_EC_CURVE = 10
        const val TAG_ORIGIN = 702
        const val TAG_ROOT_OF_TRUST = 704
        const val TAG_APPLICATION_ID = 709
        private const val PURPOSE_SIGN = 2
        private const val PURPOSE_VERIFY = 3
        private const val ALGORITHM_EC = 3
        private const val CURVE_P256 = 1
        private const val ORIGIN_GENERATED = 0
        private const val BOOT_VERIFIED = 0
    }
}

/** Google's attestation status list: revoked or suspended attestation certificates by serial. */
fun interface RevocationList {
    /** [serialHex] is lower-case hex without leading zeros, as the status list writes it. */
    fun isRevoked(serialHex: String): Boolean
}

class AttestationRefused(val code: String, message: String) : RuntimeException(message)

internal fun refuse(detail: String, code: String = "ATTESTATION_FAILED"): Nothing = throw AttestationRefused(code, detail)
