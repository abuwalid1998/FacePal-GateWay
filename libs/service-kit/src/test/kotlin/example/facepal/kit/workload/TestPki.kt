package example.facepal.kit.workload

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.math.BigInteger
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** A throwaway SPIRE: a CA and X509-SVIDs made at test time, never committed (CLAUDE.md). */
class TestPki(trustDomain: String = "facepal.local") {
    private val serial = AtomicLong(System.nanoTime())
    private val caKeys = keys()
    private val caName = X500Name("O=SPIFFE,CN=$trustDomain test CA")
    val ca: X509Certificate = build(caName, caKeys.public) {
        addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
        addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, "spiffe://$trustDomain")),
        )
    }

    class Svid(val id: String, val cert: X509Certificate, val keys: KeyPair)

    fun svid(id: String): Svid {
        val k = keys()
        val cert = build(X500Name("O=SPIRE"), k.public) {
            addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyAgreement))
            addExtension(
                Extension.extendedKeyUsage,
                false,
                ExtendedKeyUsage(arrayOf(KeyPurposeId.id_kp_serverAuth, KeyPurposeId.id_kp_clientAuth)),
            )
            addExtension(Extension.subjectAlternativeName, true, GeneralNames(GeneralName(GeneralName.uniformResourceIdentifier, id)))
        }
        return Svid(id, cert, k)
    }

    /** Writes the files spiffe-helper writes, as one rename each, so a watcher sees whole files. */
    fun write(dir: Path, svid: Svid) {
        Files.createDirectories(dir)
        put(dir.resolve(WorkloadFiles.CERT), pem("CERTIFICATE", svid.cert.encoded))
        put(dir.resolve(WorkloadFiles.KEY), pem("PRIVATE KEY", svid.keys.private.encoded))
        put(dir.resolve(WorkloadFiles.BUNDLE), pem("CERTIFICATE", ca.encoded))
    }

    /** A client context for [svid], trusting this CA, with no server identity check (the tests do that). */
    fun clientContext(svid: Svid?, protocol: String = "TLSv1.3"): SSLContext {
        val ks = KeyStore.getInstance("PKCS12").apply { load(null) }
        if (svid != null) ks.setKeyEntry("svid", svid.keys.private, CharArray(0), arrayOf(svid.cert))
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, CharArray(0)) }
        val ts = KeyStore.getInstance("PKCS12").apply {
            load(null)
            setCertificateEntry("ca", ca)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ts) }
        return SSLContext.getInstance(protocol).apply { init(kmf.keyManagers, tmf.trustManagers, null) }
    }

    private fun put(target: Path, text: String) {
        val tmp = Files.createTempFile(target.parent, ".tmp", ".pem")
        Files.writeString(tmp, text)
        Files.move(tmp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
    }

    private fun pem(type: String, der: ByteArray) =
        "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $type-----\n"

    private fun build(
        subject: X500Name,
        key: java.security.PublicKey,
        extensions: JcaX509v3CertificateBuilder.() -> Unit,
    ): X509Certificate {
        val now = Instant.now()
        val b = JcaX509v3CertificateBuilder(
            caName,
            BigInteger.valueOf(serial.incrementAndGet()),
            java.util.Date.from(now.minusSeconds(60)),
            java.util.Date.from(now.plusSeconds(3600)),
            subject,
            key,
        )
        b.extensions()
        return JcaX509CertificateConverter().getCertificate(b.build(JcaContentSignerBuilder("SHA256withECDSA").build(caKeys.private)))
    }

    private fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
}
