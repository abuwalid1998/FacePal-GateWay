package example.facepal.fpidvault.crypto

import example.facepal.fpidvault.crypto.AttestationFixtures.APP_ID
import example.facepal.fpidvault.crypto.AttestationFixtures.Apple
import example.facepal.fpidvault.crypto.AttestationFixtures.NOW
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class AppAttestTest {
    private val root = AttestationFixtures.root("Test App Attestation Root")
    private val clientData = AttestationFixtures.sha256("facepal-enrol-v1.some-key".toByteArray())
    private val app = AppAttest.App(APP_ID, allowDevelopment = false)

    private fun refusal(o: Apple, app: AppAttest.App = this.app, data: ByteArray = clientData): String {
        val a = AttestationFixtures.apple(clientData, o, root)
        return assertThrows<AttestationRefused> { AppAttest(root.cert.publicKey).verify(a.attestation, a.keyId, data, app, NOW) }.message!!
    }

    @Test
    fun `a first production attestation by the bank app passes`() {
        val a = AttestationFixtures.apple(clientData, Apple(), root)
        assertDoesNotThrow { AppAttest(root.cert.publicKey).verify(a.attestation, a.keyId, clientData, app, NOW) }
    }

    @Test
    fun `the attestation must name this device key`() {
        val other = AttestationFixtures.sha256("facepal-enrol-v1.another-key".toByteArray())
        assertEquals("the attestation does not vouch for this key", refusal(Apple(), data = other))
        assertEquals("the attestation does not vouch for this key", refusal(Apple(wrongNonce = true)))
    }

    @Test
    fun `another app, a used key or a credential mismatch is refused`() {
        assertEquals("the attestation is for another app", refusal(Apple(appId = "ZZZZZ99999.com.attacker")))
        assertEquals("the attestation is not a first attestation", refusal(Apple(counter = 1)))
        assertEquals("the credential ID is not the App Attest key", refusal(Apple(wrongCredentialId = true)))
    }

    @Test
    fun `development attestations only where the bank allows them`() {
        val dev = Apple(aaguid = AppAttest.DEVELOPMENT)
        assertEquals("the attestation comes from an environment this bank does not allow", refusal(dev))
        val a = AttestationFixtures.apple(clientData, dev, root)
        assertDoesNotThrow {
            AppAttest(root.cert.publicKey).verify(a.attestation, a.keyId, clientData, app.copy(allowDevelopment = true), NOW)
        }
    }

    @Test
    fun `a chain to another root is refused`() {
        val a = AttestationFixtures.apple(clientData, Apple(), AttestationFixtures.root("Not Apple"))
        val e = assertThrows<AttestationRefused> { AppAttest(root.cert.publicKey).verify(a.attestation, a.keyId, clientData, app, NOW) }
        assertEquals("the attestation chain does not end at Apple's App Attestation root", e.message)
    }

    @Test
    fun `the App Attest key ID must match the credential`() {
        val a = AttestationFixtures.apple(clientData, Apple(), root)
        val e = assertThrows<AttestationRefused> {
            AppAttest(root.cert.publicKey).verify(a.attestation, AttestationFixtures.sha256(a.keyId), clientData, app, NOW)
        }
        assertEquals("the attestation is for another App Attest key", e.message)
    }

    @Test
    fun `other formats and garbage are refused`() {
        assertEquals("the attestation is not an App Attest object", refusal(Apple(fmt = "packed")))
        assertThrows<AttestationRefused> {
            AppAttest(root.cert.publicKey).verify(byteArrayOf(1, 2, 3), ByteArray(32), clientData, app, NOW)
        }
    }
}
