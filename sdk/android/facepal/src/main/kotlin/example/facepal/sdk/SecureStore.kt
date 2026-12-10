package example.facepal.sdk

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import example.facepal.sdk.core.CoreStore
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Encrypts each stored value, bound to its name. */
interface StoreCipher {
    fun seal(name: String, plain: ByteArray): ByteArray

    /** Null if the value was not sealed by this cipher for this name. */
    fun open(name: String, sealed: ByteArray): ByteArray?
}

/** AES-256-GCM with a key in the Android Keystore (TEE); the app's files never hold the key. */
class KeystoreCipher(private val alias: String = "facepal.store") : StoreCipher {
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply { init(spec) }.generateKey()
    }

    override fun seal(name: String, plain: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        c.updateAAD(name.toByteArray())
        return c.iv + c.doFinal(plain)
    }

    override fun open(name: String, sealed: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, sealed, 0, 12)) }
        c.updateAAD(name.toByteArray())
        c.doFinal(sealed, 12, sealed.size - 12)
    } catch (e: Exception) {
        null
    }
}

/** The SDK's state in app-private preferences, every value sealed; a value that does not open reads as absent. */
class SecureStore(private val prefs: SharedPreferences, private val cipher: StoreCipher) : CoreStore {
    override fun get(name: String): String? {
        val sealed = prefs.getString(name, null) ?: return null
        val bytes = try {
            Base64.decode(sealed, Base64.NO_WRAP)
        } catch (e: IllegalArgumentException) {
            return null
        }
        return cipher.open(name, bytes)?.toString(Charsets.UTF_8)
    }

    override fun put(name: String, value: String?) {
        val e = prefs.edit()
        if (value ==
            null
        ) {
            e.remove(name)
        } else {
            e.putString(name, Base64.encodeToString(cipher.seal(name, value.toByteArray()), Base64.NO_WRAP))
        }
        e.commit()
    }
}
