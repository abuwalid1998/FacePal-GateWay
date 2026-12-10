package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.cbor.databind.CBORMapper
import com.nimbusds.jose.EncryptionMethod
import com.nimbusds.jose.JWEAlgorithm
import com.nimbusds.jose.JWEHeader
import com.nimbusds.jose.JWEObject
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.AESEncrypter
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import org.bouncycastle.asn1.ASN1Boolean
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Enumerated
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DERNull
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.DERSet
import org.bouncycastle.asn1.DERTaggedObject
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Date
import java.util.HexFormat

/**
 * Attestations forged with roots generated at test time, never with a real vendor key. Each
 * knob turns one property the verifiers check, so a test can break exactly one thing.
 */
object AttestationFixtures {
    private val random = SecureRandom()
    val NOW: Instant = Instant.parse("2026-12-10T10:00:00Z")
    const val PACKAGE = "ps.example.sbka.bank"
    val SIGNING_DIGEST: String = HexFormat.of().formatHex(sha256("sbka release signing certificate".toByteArray()))
    const val APP_ID = "ABCDE12345.ps.example.sbka.bank"

    fun ec(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    fun thumbprint(key: KeyPair) = ECKey.Builder(Curve.P_256, key.public as ECPublicKey).build().computeThumbprint().toString()

    fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    class Ca(val name: String, val keys: KeyPair = ec(), val cert: X509Certificate)

    fun root(name: String = "Test Attestation Root"): Ca {
        val keys = ec()
        return Ca(name, keys, cert(name, keys.public, name, keys, ca = true))
    }

    fun intermediate(parent: Ca, name: String = "Test Attestation Intermediate"): Ca {
        val keys = ec()
        return Ca(name, keys, cert(name, keys.public, parent.name, parent.keys, ca = true))
    }

    fun cert(
        subject: String,
        key: java.security.PublicKey,
        issuer: String,
        issuerKeys: KeyPair,
        ca: Boolean = false,
        extensions: Map<String, ByteArray> = emptyMap(),
        serial: BigInteger = BigInteger(63, random),
        notAfter: Instant = NOW.plus(3650, ChronoUnit.DAYS),
    ): X509Certificate {
        val b = JcaX509v3CertificateBuilder(
            X500Name("CN=$issuer"),
            serial,
            Date.from(NOW.minus(1, ChronoUnit.DAYS)),
            Date.from(notAfter),
            X500Name("CN=$subject"),
            key,
        )
        if (ca) b.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        extensions.forEach { (oid, value) -> b.addExtension(ASN1ObjectIdentifier(oid), false, value) }
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(issuerKeys.private)
        return JcaX509CertificateConverter().getCertificate(b.build(signer))
    }

    // ---- Android ----

    data class Android(
        val attestationLevel: Int = 1,
        val keyMintLevel: Int = 1,
        val origin: Int = 0,
        val algorithm: Int = 3,
        val curve: Int = 1,
        val purposes: List<Int> = listOf(2),
        val deviceLocked: Boolean = true,
        val bootState: Int = 0,
        val packages: List<String> = listOf(PACKAGE),
        val digests: List<String> = listOf(SIGNING_DIGEST),
        val originInSoftwareList: Boolean = false,
        val withExtension: Boolean = true,
        val garbledExtension: Boolean = false,
    )

    class AndroidChain(
        val device: KeyPair,
        val challenge: ByteArray,
        val chain: List<X509Certificate>,
        val root: Ca,
        val leafSerial: BigInteger,
    )

    fun android(
        o: Android = Android(),
        root: Ca = root(),
        device: KeyPair = ec(),
        challenge: ByteArray = ByteArray(32).also {
            random.nextBytes(it)
        },
    ): AndroidChain {
        val intermediate = intermediate(root)
        val ext = when {
            !o.withExtension -> emptyMap()
            o.garbledExtension -> mapOf(AndroidKeyAttestation.KEY_DESCRIPTION_OID to byteArrayOf(1, 2, 3))
            else -> mapOf(AndroidKeyAttestation.KEY_DESCRIPTION_OID to keyDescription(o, challenge))
        }
        val serial = BigInteger(63, random)
        val leaf = cert("Android Keystore Key", device.public, intermediate.name, intermediate.keys, extensions = ext, serial = serial)
        return AndroidChain(device, challenge, listOf(leaf, intermediate.cert, root.cert), root, serial)
    }

    private fun tagged(tag: Int, v: ASN1Encodable) = DERTaggedObject(true, tag, v)

    private fun keyDescription(o: Android, challenge: ByteArray): ByteArray {
        val appId = DERSequence(
            arrayOf(
                DERSet(o.packages.map { DERSequence(arrayOf(DEROctetString(it.toByteArray()), ASN1Integer(42))) }.toTypedArray()),
                DERSet(o.digests.map { DEROctetString(HexFormat.of().parseHex(it)) }.toTypedArray()),
            ),
        )
        val rootOfTrust = DERSequence(
            arrayOf(
                DEROctetString(ByteArray(32)),
                ASN1Boolean.getInstance(o.deviceLocked),
                ASN1Enumerated(o.bootState),
                DEROctetString(ByteArray(32)),
            ),
        )
        val hardware = mutableListOf<ASN1Encodable>(
            tagged(1, DERSet(o.purposes.map { ASN1Integer(it.toLong()) }.toTypedArray())),
            tagged(2, ASN1Integer(o.algorithm.toLong())),
            tagged(3, ASN1Integer(256)),
            tagged(10, ASN1Integer(o.curve.toLong())),
            tagged(503, DERNull.INSTANCE),
            tagged(704, rootOfTrust),
        )
        val software = mutableListOf<ASN1Encodable>(tagged(709, DEROctetString(appId.encoded)))
        if (o.originInSoftwareList) {
            software.add(
                tagged(702, ASN1Integer(o.origin.toLong())),
            )
        } else {
            hardware.add(5, tagged(702, ASN1Integer(o.origin.toLong())))
        }
        return DERSequence(
            arrayOf(
                ASN1Integer(300),
                ASN1Enumerated(o.attestationLevel),
                ASN1Integer(300),
                ASN1Enumerated(o.keyMintLevel),
                DEROctetString(challenge),
                DEROctetString(ByteArray(0)),
                DERSequence(software.toTypedArray()),
                DERSequence(hardware.toTypedArray()),
            ),
        ).encoded
    }

    // ---- Play Integrity ----

    class IntegrityKeys(val aes: ByteArray = ByteArray(32).also { random.nextBytes(it) }, val signing: KeyPair = ec()) {
        val keys get() = PlayIntegrity.Keys(aes, signing.public as ECPublicKey)
    }

    fun verdict(
        nonce: String,
        packageName: String = PACKAGE,
        recognition: String = "PLAY_RECOGNIZED",
        digests: List<String> = listOf(Base64.getUrlEncoder().withoutPadding().encodeToString(HexFormat.of().parseHex(SIGNING_DIGEST))),
        device: List<String> = listOf("MEETS_DEVICE_INTEGRITY"),
        at: Instant = NOW,
    ): Map<String, Any> = mapOf(
        "requestDetails" to mapOf("requestPackageName" to packageName, "nonce" to nonce, "timestampMillis" to at.toEpochMilli().toString()),
        "appIntegrity" to mapOf(
            "appRecognitionVerdict" to recognition,
            "packageName" to packageName,
            "certificateSha256Digest" to digests,
            "versionCode" to "42",
        ),
        "deviceIntegrity" to mapOf("deviceRecognitionVerdict" to device),
        "accountDetails" to mapOf("appLicensingVerdict" to "LICENSED"),
    )

    fun integrityToken(payload: Map<String, Any>, keys: IntegrityKeys, alg: JWEAlgorithm = JWEAlgorithm.A256KW): String {
        val jws = JWSObject(JWSHeader(JWSAlgorithm.ES256), Payload(ObjectMapper().writeValueAsString(payload)))
        jws.sign(ECDSASigner(keys.signing.private as java.security.interfaces.ECPrivateKey))
        val jwe = JWEObject(JWEHeader(alg, EncryptionMethod.A256GCM), Payload(jws.serialize()))
        jwe.encrypt(if (alg == JWEAlgorithm.DIR) com.nimbusds.jose.crypto.DirectEncrypter(keys.aes) else AESEncrypter(keys.aes))
        return jwe.serialize()
    }

    // ---- App Attest ----

    data class Apple(
        val appId: String = APP_ID,
        val counter: Int = 0,
        val aaguid: ByteArray = AppAttest.PRODUCTION,
        val wrongNonce: Boolean = false,
        val wrongCredentialId: Boolean = false,
        val fmt: String = "apple-appattest",
    )

    class AppleAttestation(val keyId: ByteArray, val attestation: ByteArray, val root: Ca)

    fun apple(clientDataHash: ByteArray, o: Apple = Apple(), root: Ca = root("Test App Attestation Root")): AppleAttestation {
        val intermediate = intermediate(root, "Test App Attestation CA 1")
        val cred = ec()
        val point = SubjectPublicKeyInfo.getInstance(cred.public.encoded).publicKeyData.bytes
        val keyId = sha256(point)
        val credId = if (o.wrongCredentialId) sha256(keyId) else keyId
        val authData = java.io.ByteArrayOutputStream().apply {
            write(sha256(o.appId.toByteArray()))
            write(0x41)
            write(java.nio.ByteBuffer.allocate(4).putInt(o.counter).array())
            write(o.aaguid)
            write(java.nio.ByteBuffer.allocate(2).putShort(credId.size.toShort()).array())
            write(credId)
            write(ByteArray(77)) // COSE key; not read by the verifier
        }.toByteArray()
        val nonce = sha256(authData + if (o.wrongNonce) sha256(clientDataHash) else clientDataHash)
        val nonceExt = DERSequence(arrayOf<ASN1Encodable>(DERTaggedObject(true, 1, DEROctetString(nonce)))).encoded
        val credCert = cert(
            "App Attest credential",
            cred.public,
            intermediate.name,
            intermediate.keys,
            extensions = mapOf(
                AppAttest.NONCE_OID to nonceExt,
            ),
        )
        val obj = mapOf(
            "fmt" to o.fmt,
            "attStmt" to mapOf("x5c" to listOf(credCert.encoded, intermediate.cert.encoded), "receipt" to ByteArray(16)),
            "authData" to authData,
        )
        return AppleAttestation(keyId, CBORMapper().writeValueAsBytes(obj), root)
    }
}
