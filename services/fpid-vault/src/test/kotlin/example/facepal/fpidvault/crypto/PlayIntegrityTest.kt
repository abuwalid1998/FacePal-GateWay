package example.facepal.fpidvault.crypto

import com.nimbusds.jose.JWEAlgorithm
import example.facepal.fpidvault.crypto.AttestationFixtures.NOW
import example.facepal.fpidvault.crypto.AttestationFixtures.PACKAGE
import example.facepal.fpidvault.crypto.AttestationFixtures.SIGNING_DIGEST
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import java.time.temporal.ChronoUnit

class PlayIntegrityTest {
    private val keys = AttestationFixtures.IntegrityKeys()
    private val app = PlayIntegrity.App(PACKAGE, setOf(SIGNING_DIGEST))
    private val nonce = "bm9uY2UtZm9yLXRoaXMta2V5LWFuZC1jaGFsbGVuZ2U"

    private fun refusal(payload: Map<String, Any>, k: AttestationFixtures.IntegrityKeys = keys): String = assertThrows<AttestationRefused> {
        PlayIntegrity().verify(AttestationFixtures.integrityToken(payload, k), keys.keys, app, nonce, NOW)
    }.message!!

    @Test
    fun `a fresh verdict for the bank app on a sound device passes`() {
        assertDoesNotThrow {
            PlayIntegrity().verify(AttestationFixtures.integrityToken(AttestationFixtures.verdict(nonce), keys), keys.keys, app, nonce, NOW)
        }
    }

    @Test
    fun `strong integrity alone is enough`() {
        val v = AttestationFixtures.verdict(nonce, device = listOf("MEETS_STRONG_INTEGRITY"))
        assertDoesNotThrow { PlayIntegrity().verify(AttestationFixtures.integrityToken(v, keys), keys.keys, app, nonce, NOW) }
    }

    @Test
    fun `a verdict for another key or app is refused`() {
        assertEquals("the verdict does not vouch for this key", refusal(AttestationFixtures.verdict("another-nonce")))
        assertEquals("the verdict is for another app", refusal(AttestationFixtures.verdict(nonce, packageName = "com.attacker")))
        assertEquals(
            "the app is not signed with the bank's certificate",
            refusal(AttestationFixtures.verdict(nonce, digests = listOf("AAAA"))),
        )
    }

    @Test
    fun `an unrecognised app or a weak device is refused`() {
        assertEquals(
            "the app is not the one Play distributes",
            refusal(AttestationFixtures.verdict(nonce, recognition = "UNRECOGNIZED_VERSION")),
        )
        assertEquals(
            "the device does not meet Play's device integrity",
            refusal(AttestationFixtures.verdict(nonce, device = listOf("MEETS_BASIC_INTEGRITY"))),
        )
        assertEquals("the device does not meet Play's device integrity", refusal(AttestationFixtures.verdict(nonce, device = emptyList())))
    }

    @Test
    fun `an old or future verdict is refused`() {
        assertEquals("the verdict is too old", refusal(AttestationFixtures.verdict(nonce, at = NOW.minus(11, ChronoUnit.MINUTES))))
        assertEquals("the verdict is too old", refusal(AttestationFixtures.verdict(nonce, at = NOW.plus(5, ChronoUnit.MINUTES))))
    }

    @Test
    fun `a verdict under another app's keys is refused`() {
        val other = AttestationFixtures.IntegrityKeys()
        assertEquals("the verdict cannot be decrypted with the bank app's key", refusal(AttestationFixtures.verdict(nonce), other))
        // Right wrapping key, wrong signer: decrypts, then fails the signature.
        val forged = AttestationFixtures.IntegrityKeys(aes = keys.aes)
        assertEquals("the verdict's signature does not verify", refusal(AttestationFixtures.verdict(nonce), forged))
    }

    @Test
    fun `garbage and other wrappings are refused`() {
        assertThrows<AttestationRefused> { PlayIntegrity().verify("not.a.token", keys.keys, app, nonce, NOW) }
        val direct = AttestationFixtures.integrityToken(AttestationFixtures.verdict(nonce), keys, JWEAlgorithm.DIR)
        val e = assertThrows<AttestationRefused> { PlayIntegrity().verify(direct, keys.keys, app, nonce, NOW) }
        assertEquals("the verdict is not wrapped as Play wraps it", e.message)
    }

    @Test
    fun `digests compare as hex whatever their spelling`() {
        assertEquals(SIGNING_DIGEST, PlayIntegrity.normalise(SIGNING_DIGEST.uppercase().chunked(2).joinToString(":")))
    }
}
