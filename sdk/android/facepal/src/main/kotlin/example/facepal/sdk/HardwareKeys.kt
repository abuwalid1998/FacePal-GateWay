package example.facepal.sdk

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import example.facepal.sdk.core.Attestation
import example.facepal.sdk.core.DeviceKey
import example.facepal.sdk.core.EnrolmentKey
import example.facepal.sdk.core.Es256
import example.facepal.sdk.core.KeyCreationFailed
import example.facepal.sdk.core.KeyMaker
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

private const val PROVIDER = "AndroidKeyStore"

/**
 * The device key in the Android Keystore: generated inside StrongBox or the TEE, never
 * exportable. Signing happens in the secure hardware; this object only holds its alias.
 */
class AndroidKeystoreDeviceKey internal constructor(private val alias: String) : DeviceKey {
    private val store = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override val publicKey: ECPublicKey = store.getCertificate(alias).publicKey as ECPublicKey

    override fun sign(input: ByteArray): ByteArray {
        val key = store.getKey(alias, null) as PrivateKey
        val der = Signature.getInstance("SHA256withECDSA").run {
            initSign(key)
            update(input)
            sign()
        }
        return Es256.rawFromDer(der)
    }

    companion object {
        fun load(alias: String): AndroidKeystoreDeviceKey? {
            val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
            return if (store.containsAlias(alias)) AndroidKeystoreDeviceKey(alias) else null
        }

        fun delete(alias: String) {
            KeyStore.getInstance(PROVIDER).apply { load(null) }.takeIf { it.containsAlias(alias) }?.deleteEntry(alias)
        }
    }
}

/** Proves the new key to the FPID vault: Play Integrity in production, a sandbox token in sandbox. */
fun interface Attestor {
    /** Throws [KeyCreationFailed] if the platform cannot attest now; setup then stops (fail closed). */
    fun attest(key: DeviceKey, challenge: ByteArray, chain: List<ByteArray>): Attestation
}

/**
 * Makes the enrolment key (customer journey A.6, ADR-0020): P-256, signing only, StrongBox if the
 * phone has one, else the TEE, with the key attestation challenge bound to Play Integrity. A key
 * that lands in software is deleted and setup stops, unless the bank runs a sandbox build that
 * explicitly allows it (emulators in tests); the vault refuses such keys outside sandbox anyway.
 */
class HardwareKeyMaker(
    private val alias: String,
    private val attestor: Attestor,
    private val allowSoftware: Boolean,
    private val random: SecureRandom = SecureRandom(),
) : KeyMaker {
    override fun create(): EnrolmentKey {
        AndroidKeystoreDeviceKey.delete(alias)
        val challenge = ByteArray(32).also { random.nextBytes(it) }
        val strongBox = try {
            generate(challenge, strongBox = true)
            true
        } catch (e: StrongBoxUnavailableException) {
            generate(challenge, strongBox = false)
            false
        } catch (e: Exception) {
            throw KeyCreationFailed("KEY_NOT_IN_HARDWARE", "the key could not be generated")
        }
        val storage = KeyStorage.of(securityLevel(), strongBox)
            ?: if (allowSoftware) {
                KeyStorage.SOFTWARE_SANDBOX
            } else {
                AndroidKeystoreDeviceKey.delete(alias)
                throw KeyCreationFailed("KEY_NOT_IN_HARDWARE", "the key is not in secure hardware")
            }
        val key = AndroidKeystoreDeviceKey(alias)
        val chain = KeyStore.getInstance(PROVIDER).apply { load(null) }.getCertificateChain(alias)?.map { it.encoded }.orEmpty()
        val attestation = try {
            attestor.attest(key, challenge, chain)
        } catch (e: KeyCreationFailed) {
            AndroidKeystoreDeviceKey.delete(alias)
            throw e
        }
        return EnrolmentKey(key, storage, attestation)
    }

    private fun generate(challenge: ByteArray, strongBox: Boolean) {
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_SIGN)
            .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            .setDigests(KeyProperties.DIGEST_SHA256)
            .setAttestationChallenge(challenge)
            .setIsStrongBoxBacked(strongBox)
            .setUnlockedDeviceRequired(true)
            .build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).apply { initialize(spec) }.generateKeyPair()
    }

    @Suppress("DEPRECATION")
    private fun securityLevel(): Int {
        val key = KeyStore.getInstance(PROVIDER).apply { load(null) }.getKey(alias, null) as PrivateKey
        val info = KeyFactory.getInstance(key.algorithm, PROVIDER).getKeySpec(key, KeyInfo::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            info.securityLevel
        } else if (info.isInsideSecureHardware) {
            KeyStorage.LEGACY_SECURE
        } else {
            KeyProperties.SECURITY_LEVEL_SOFTWARE
        }
    }
}

/** The payment-v1 key_storage value for a Keystore security level. */
object KeyStorage {
    const val SOFTWARE_SANDBOX = "software_sandbox"

    /** Before Android 12 the Keystore says only "inside secure hardware". */
    internal const val LEGACY_SECURE = 1000

    /** Null for anything that is not certainly secure hardware: fail closed. */
    fun of(level: Int, strongBoxRequested: Boolean): String? = when (level) {
        KeyProperties.SECURITY_LEVEL_STRONGBOX -> "strongbox"
        KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT -> "tee"
        // Generation with setIsStrongBoxBacked(true) succeeds only in StrongBox.
        LEGACY_SECURE -> if (strongBoxRequested) "strongbox" else "tee"
        else -> null // SOFTWARE, UNKNOWN, UNKNOWN_SECURE
    }
}
