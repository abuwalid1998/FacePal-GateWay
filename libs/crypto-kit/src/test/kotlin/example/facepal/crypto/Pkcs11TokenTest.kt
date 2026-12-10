package example.facepal.crypto

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey

/** Against a real SoftHSM token created by the Gradle test task with generated PINs. */
class Pkcs11TokenTest {
    private lateinit var config: Pkcs11Config

    @BeforeEach
    fun token() {
        val dir = System.getenv("FACEPAL_TEST_SOFTHSM_DIR")?.let(::File)
        assumeTrue(dir != null && File(dir, "pin").exists(), "SoftHSM not installed")
        config = Pkcs11Config(File(dir, "library").readText(), File(dir, "pin").path, slot = File(dir, "slot").readText().toLong())
    }

    @Test
    fun `a key created in the token signs ES256 that verifies with its published JWK`() {
        val token = Pkcs11Token(config)
        val signer = token.create("link-create-test")
        val jws = StrictJws.parse(signer.sign("facepal-link+jws", """{"request_id":"rq_x"}"""), "facepal-link+jws")
        assertEquals("link-create-test", jws.keyId)
        assertTrue(jws.isSignedBy(signer.publicJwk.toECPublicKey()))
        assertFalse(signer.publicJwk.isPrivate)
    }

    @Test
    fun `the private key cannot be read out of the token`() {
        val token = Pkcs11Token(config)
        token.create("link-export-test")
        val ks = KeyStore.getInstance("PKCS11", token.provider).apply { load(null, File(config.pinFile).readText().toCharArray()) }
        val key = ks.getKey("link-export-test", null) as PrivateKey
        assertNull(key.encoded, "a sensitive, non-extractable key has no encoding")
        assertFalse(key.toString().contains("private value"), key.toString())
    }

    @Test
    fun `a key is found again by alias from a new session`() {
        val first = Pkcs11Token(config).create("link-reload-test")
        val again = Pkcs11Token(config)
        assertTrue("link-reload-test" in again.aliases())
        val signer = again.signer("link-reload-test")
        assertEquals(first.publicJwk.toPublicJWK(), signer.publicJwk.toPublicJWK())
        val jws = StrictJws.parse(signer.sign("facepal-link+jws", "{}"), "facepal-link+jws")
        assertTrue(jws.isSignedBy(first.publicJwk.toECPublicKey()))
    }

    // The JWKS publishes the engine's instruction key, which another process may create later.
    @Test
    fun `a token sees a key created elsewhere after a reload`() {
        val reader = Pkcs11Token(config)
        val created = Pkcs11Token(config).create("instruction-reload-test")
        reader.reload()
        assertTrue(reader.has("instruction-reload-test"))
        assertEquals(created.publicJwk.toPublicJWK(), reader.signer("instruction-reload-test").publicJwk.toPublicJWK())
    }

    @Test
    fun `keys are created only when allowed and never twice`() {
        val token = Pkcs11Token(config)
        assertThrows(IllegalStateException::class.java) { token.signerOrCreate("link-missing-test", allowCreate = false) }
        token.signerOrCreate("link-once-test", allowCreate = true)
        assertThrows(IllegalArgumentException::class.java) { token.create("link-once-test") }
    }
}
