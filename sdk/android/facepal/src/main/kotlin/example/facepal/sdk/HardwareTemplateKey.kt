package example.facepal.sdk

import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyInfo
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import example.facepal.facereader.core.TemplateKey
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/**
 * The key that seals the face template (stage R.5, ADR-0022, decision 4).
 *
 * AES-256-GCM in the Android Keystore. It lives in StrongBox when the phone has one, otherwise in
 * the TEE. It is non-exportable, and the IV is always chosen by the Keystore. A key that turns
 * out not to be in secure hardware is deleted and refused, so the reader fails closed and the SDK
 * falls back to the bank's confirmation. Security review: crypto code.
 */
class HardwareTemplateKey(private val alias: String = "facepal.facereader.template") : TemplateKey {
    override fun get(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        val key = (ks.getKey(alias, null) as? SecretKey) ?: generate()
        if (!inSecureHardware(key)) {
            ks.deleteEntry(alias)
            throw IllegalStateException("the template key is not in secure hardware")
        }
        return key
    }

    override fun destroy() {
        KeyStore.getInstance(KEYSTORE).apply { load(null) }.deleteEntry(alias)
    }

    private fun generate(): SecretKey {
        fun spec(strongBox: Boolean): KeyGenParameterSpec = KeyGenParameterSpec
            .Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .setIsStrongBoxBacked(strongBox)
            .build()
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        return try {
            generator.init(spec(strongBox = true))
            generator.generateKey()
        } catch (e: StrongBoxUnavailableException) {
            generator.init(spec(strongBox = false))
            generator.generateKey()
        }
    }

    private fun inSecureHardware(key: SecretKey): Boolean {
        val info = SecretKeyFactory.getInstance(key.algorithm, KEYSTORE).getKeySpec(key, KeyInfo::class.java) as KeyInfo
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            info.securityLevel == KeyProperties.SECURITY_LEVEL_STRONGBOX ||
                info.securityLevel == KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT
        } else {
            @Suppress("DEPRECATION")
            info.isInsideSecureHardware
        }
    }

    private companion object {
        const val KEYSTORE = "AndroidKeyStore"
    }
}
