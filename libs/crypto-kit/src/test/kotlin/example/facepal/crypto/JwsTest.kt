package example.facepal.crypto

import com.nimbusds.jose.util.Base64URL
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.interfaces.ECPublicKey

class JwsTest {
    private val type = "facepal-link+jws"
    private val signer = TestKeys.signer("link-test")
    private val public = signer.publicJwk.toECPublicKey()

    private fun b64(s: String) = Base64URL.encode(s).toString()

    private fun withHeader(header: String, from: String = signer.sign(type, """{"a":1}""")): String {
        val parts = from.split('.')
        return b64(header) + "." + parts[1] + "." + parts[2]
    }

    /** The same 6-bit group's top bits with different unused low bits: decodes to the same bytes. */
    private fun nextSpelling(c: Char): Char {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        return alphabet[alphabet.indexOf(c) xor 1]
    }

    @Test
    fun `a signed JWS reads back and verifies`() {
        val jws = StrictJws.parse(signer.sign(type, """{"amount":"87.50"}"""), type)
        assertEquals("link-test", jws.keyId)
        assertArrayEquals("""{"amount":"87.50"}""".toByteArray(), jws.payload)
        assertTrue(jws.isSignedBy(public))
    }

    @Test
    fun `another key, a changed payload or a changed signature does not verify`() {
        val compact = signer.sign(type, """{"amount":"87.50"}""")
        assertFalse(StrictJws.parse(compact, type).isSignedBy(TestKeys.p256().public as ECPublicKey))
        val parts = compact.split('.')
        assertFalse(StrictJws.parse(parts[0] + "." + b64("""{"amount":"8750.00"}""") + "." + parts[2], type).isSignedBy(public))
        val sig = Base64URL(parts[2]).decode().also { it[10] = (it[10] + 1).toByte() }
        assertFalse(StrictJws.parse(parts[0] + "." + parts[1] + "." + Base64URL.encode(sig), type).isSignedBy(public))
    }

    @Test
    fun `the public JWK carries no private part`() {
        assertNull(signer.publicJwk.d)
        assertFalse(signer.publicJwk.isPrivate)
        assertFalse(signer.publicJwk.toJSONString().contains("\"d\""))
    }

    @Test
    fun `malformed or dangerous JWS are refused before any key is used`() {
        val good = signer.sign(type, """{"a":1}""")
        val parts = good.split('.')
        val refused =
            mapOf(
                "two parts" to parts[0] + "." + parts[1],
                "four parts" to "$good.x",
                "empty signature" to parts[0] + "." + parts[1] + ".",
                "not base64url" to parts[0] + "." + parts[1] + "." + parts[2] + "+",
                "alg none" to withHeader("""{"alg":"none","kid":"link-test","typ":"$type"}"""),
                "alg HS256" to withHeader("""{"alg":"HS256","kid":"link-test","typ":"$type"}"""),
                "alg ES384" to withHeader("""{"alg":"ES384","kid":"link-test","typ":"$type"}"""),
                "embedded jwk" to withHeader(
                    """{"alg":"ES256","kid":"link-test","typ":"$type","jwk":${signer.publicJwk.toJSONString()}}""",
                ),
                "jku" to withHeader("""{"alg":"ES256","kid":"link-test","typ":"$type","jku":"https://evil.test/k"}"""),
                "crit" to withHeader("""{"alg":"ES256","kid":"link-test","typ":"$type","crit":["exp"],"exp":1}"""),
                "wrong typ" to withHeader("""{"alg":"ES256","kid":"link-test","typ":"JWT"}"""),
                "no typ" to withHeader("""{"alg":"ES256","kid":"link-test"}"""),
                "no kid" to withHeader("""{"alg":"ES256","typ":"$type"}"""),
                "blank kid" to withHeader("""{"alg":"ES256","kid":"","typ":"$type"}"""),
                "duplicate alg" to withHeader("""{"alg":"HS256","alg":"ES256","kid":"link-test","typ":"$type"}"""),
                "non-canonical signature encoding" to parts[0] + "." + parts[1] + "." + parts[2].dropLast(
                    1,
                ) + nextSpelling(parts[2].last()),
                "DER signature" to parts[0] + "." + parts[1] + "." + Base64URL.encode(ByteArray(70) { 1 }),
                "too long" to good + "A".repeat(9000),
            )
        for ((name, compact) in refused) {
            assertThrows(JwsFormatException::class.java, { StrictJws.parse(compact, type) }, name)
        }
    }
}
