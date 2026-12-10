package example.facepal.crypto

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Provider
import java.security.Security
import java.security.cert.Certificate
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.time.Duration
import java.time.Instant
import java.util.Date

/**
 * Where FacePal's signing keys live: a PKCS#11 token (SoftHSM locally, the HSM in each site).
 * [pinFile] is a file rendered by Vault, never a value in config. Exactly one of [slot] or
 * [slotListIndex] picks the token.
 */
data class Pkcs11Config(val library: String, val pinFile: String, val slot: Long? = null, val slotListIndex: Int? = null) {
    init {
        require((slot == null) != (slotListIndex == null)) { "set exactly one of slot or slotListIndex" }
    }
}

/**
 * Signing keys in a PKCS#11 token. Private keys are created inside the token as sensitive,
 * non-extractable token objects and are only ever used through their handle: this class cannot
 * read, export or log key material.
 */
class Pkcs11Token(config: Pkcs11Config) {
    val provider: Provider
    private val keyStore: KeyStore
    private val pin: CharArray

    init {
        val select = config.slot?.let { "slot = $it" } ?: "slotListIndex = ${config.slotListIndex}"
        val text =
            """
            name = facepal
            library = ${config.library}
            $select
            attributes(generate, CKO_PRIVATE_KEY, *) = {
              CKA_TOKEN = true
              CKA_PRIVATE = true
              CKA_SENSITIVE = true
              CKA_EXTRACTABLE = false
              CKA_SIGN = true
            }
            attributes(generate, CKO_PUBLIC_KEY, *) = {
              CKA_TOKEN = true
              CKA_VERIFY = true
            }
            """.trimIndent()
        val base = Security.getProvider("SunPKCS11") ?: error("SunPKCS11 provider not available in this JDK")
        provider = base.configure("--$text")
        pin = File(config.pinFile).readText().trim().toCharArray()
        keyStore = KeyStore.getInstance("PKCS11", provider).apply { load(null, pin) }
    }

    fun has(alias: String): Boolean = keyStore.isKeyEntry(alias)

    /** Lists the token's keys again: another process may have created one since (local runs). */
    @Synchronized
    fun reload() {
        keyStore.load(null, pin)
    }

    fun aliases(): List<String> = keyStore.aliases().toList().filter { keyStore.isKeyEntry(it) }.sorted()

    /** The signer for an existing key. */
    fun signer(alias: String): JwsSigner {
        val key = keyStore.getKey(alias, null) as? PrivateKey ?: error("no private key '$alias' in the token")
        val public = keyStore.getCertificate(alias)?.publicKey as? ECPublicKey ?: error("no public key for '$alias'")
        return EcJwsSigner(alias, key, public, provider)
    }

    /**
     * Creates a P-256 key inside the token under [alias] (a key ceremony in production; at start-up
     * locally when allowed). The self-signed certificate only carries the public key so the key can
     * be found again by alias; nothing trusts it.
     */
    fun create(alias: String): JwsSigner {
        require(!has(alias)) { "key '$alias' already exists" }
        val generator = KeyPairGenerator.getInstance("EC", provider)
        generator.initialize(ECGenParameterSpec("secp256r1"))
        val pair = generator.generateKeyPair()
        val now = Instant.now()
        val name = X500Name("CN=facepal $alias")
        val holder =
            JcaX509v3CertificateBuilder(
                name,
                BigInteger.valueOf(now.toEpochMilli()),
                Date.from(now.minusSeconds(60)),
                Date.from(now.plus(Duration.ofDays(3650))),
                name,
                pair.public,
            ).build(JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(pair.private))
        val cert: Certificate = JcaX509CertificateConverter().getCertificate(holder)
        keyStore.setKeyEntry(alias, pair.private, null, arrayOf(cert))
        return signer(alias)
    }

    fun signerOrCreate(alias: String, allowCreate: Boolean): JwsSigner = when {
        has(alias) -> signer(alias)
        allowCreate -> create(alias)
        else -> error("no key '$alias' in the token and creating keys is not allowed here")
    }
}
