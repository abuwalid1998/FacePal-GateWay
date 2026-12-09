package example.facepal.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File

/** Against a real dev Vault (LocalVault). */
class FieldCipherTest {
    private val vault = LocalVault.transitKey("crypto-kit-test")
    private val cipher = VaultTransit(vault.address, vault.tokenFile, "crypto-kit-test")

    @Test
    fun `a ciphertext decrypts only under its own context`() {
        val c = cipher.encrypt("acct_tok_A1", "sbka/fp_A")
        assertTrue(c.startsWith("vault:v1:") && !c.contains("acct_tok_A1"))
        assertEquals("acct_tok_A1", cipher.decrypt(c, "sbka/fp_A"))
        assertThrows<VaultUnavailable> { cipher.decrypt(c, "sbka/fp_B") }
        assertNotEquals(c, cipher.encrypt("acct_tok_A1", "sbka/fp_A"), "encryption is randomised")
    }

    @Test
    fun `hmac is keyed and stable`() {
        assertEquals(cipher.hmac("x"), cipher.hmac("x"))
        assertNotEquals(cipher.hmac("x"), cipher.hmac("y"))
    }

    @Test
    fun `a bad token or an unknown key fails without echoing input`() {
        val wrong = File.createTempFile("token", "").apply {
            writeText("not-the-token")
            deleteOnExit()
        }
        val e = assertThrows<VaultUnavailable> { VaultTransit(vault.address, wrong.path, "crypto-kit-test").encrypt("secret-ref", "c") }
        assertTrue(!e.message!!.contains("secret-ref"))
        assertThrows<IllegalArgumentException> { VaultTransit(vault.address, vault.tokenFile, "../sys") }
    }
}
