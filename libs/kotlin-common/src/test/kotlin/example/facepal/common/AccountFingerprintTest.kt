package example.facepal.common

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AccountFingerprintTest {
    @Test
    fun `FD-07 one account of one bank has one fingerprint, which does not show the reference`() {
        val f = AccountFingerprint.of("sbkb", "acct_tok_9f2c1e")
        assertTrue(AccountFingerprint.isOne(f), f)
        assertEquals(f, AccountFingerprint.of("sbkb", "acct_tok_9f2c1e"))
        assertNotEquals(f, AccountFingerprint.of("sbka", "acct_tok_9f2c1e"), "bound to the bank")
        assertNotEquals(f, AccountFingerprint.of("sbkb", "acct_tok_9f2c1f"))
        assertFalse("9f2c1e" in f)
    }

    @Test
    fun `FD-07 an IBAN or a card number is not an account reference`() {
        assertTrue(AccountFingerprint.isReference("acct_tok_9f2c1e"))
        assertFalse(AccountFingerprint.isReference("PS86SBKB000000000000000000002"))
        assertFalse(AccountFingerprint.isReference("4" + "0".repeat(15)))
        assertFalse(AccountFingerprint.isReference("two words"))
    }
}
