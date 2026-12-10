package example.facepal.sdk

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM with a key made at test time; phones use [KeystoreCipher]. */
class TestCipher : StoreCipher {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    override fun seal(name: String, plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)) }
        c.updateAAD(name.toByteArray())
        return iv + c.doFinal(plain)
    }

    override fun open(name: String, sealed: ByteArray): ByteArray? = try {
        val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12)) }
        c.updateAAD(name.toByteArray())
        c.doFinal(sealed, 12, sealed.size - 12)
    } catch (e: Exception) {
        null
    }
}
