package example.facepal.sdk.core

import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.File
import java.security.SecureRandom

class CryptoTest {
    private val key = SoftwareKey()

    @Test
    fun `a JWS the SDK signs verifies with the device key and carries its thumbprint`() {
        val jws = Jws.sign("facepal-approval+jws", """{"a":1}""", key)
        val parsed = Jws.parse(jws, "facepal-approval+jws")
        assertTrue(parsed.isSignedBy(key.publicKey))
        assertEquals(key.keyId, parsed.kid)
        assertFalse(parsed.isSignedBy(SoftwareKey().publicKey))
    }

    @Test
    fun `a JWS with the wrong type, algorithm, crit or signature length is refused before any key`() {
        val good = Jws.sign("facepal-link+jws", "{}", key)
        assertThrows<IllegalArgumentException> { Jws.parse(good, "facepal-settings+jws") }
        val (h, p, s) = good.split('.')
        fun header(json: String) = B64.url(json) + ".$p.$s"
        assertThrows<IllegalArgumentException> { Jws.parse(header("""{"alg":"none","typ":"facepal-link+jws"}"""), "facepal-link+jws") }
        assertThrows<IllegalArgumentException> { Jws.parse(header("""{"alg":"HS256","typ":"facepal-link+jws"}"""), "facepal-link+jws") }
        assertThrows<IllegalArgumentException> {
            Jws.parse(header("""{"alg":"ES256","typ":"facepal-link+jws","crit":["x"]}"""), "facepal-link+jws")
        }
        assertThrows<IllegalArgumentException> { Jws.parse("$h.$p.${B64.url(ByteArray(70))}", "facepal-link+jws") }
        assertThrows<IllegalArgumentException> { Jws.parse("$h.$p", "facepal-link+jws") }
        assertThrows<IllegalArgumentException> { Jws.parse("$h.$p.$s=", "facepal-link+jws") }
    }

    @Test
    fun `DER and raw signatures convert both ways, including short integers`() {
        val random = SecureRandom()
        repeat(200) {
            val raw = ByteArray(64).also { random.nextBytes(it) }
            if (it % 3 == 0) raw.fill(0, 0, 2) // leading zeros
            if (it % 5 == 0) raw[32] = 0x80.toByte() // high bit, needs a pad byte
            assertArrayEquals(raw, Es256.rawFromDer(Es256.derFromRaw(raw)))
        }
    }

    @Test
    fun `the thumbprint is RFC 7638 and a JWKS with a private key is refused`() {
        // RFC 7638 section 3.1's key is RSA; this checks the P-256 member order and hashing instead.
        val expected = B64.url(sha256("""{"crv":"P-256","kty":"EC","x":"${Es256.x(key.publicKey)}","y":"${Es256.y(key.publicKey)}"}"""))
        assertEquals(expected, key.keyId)
        assertEquals(43, key.keyId.length)
        val withD = """{"keys":[{"kty":"EC","crv":"P-256","kid":"k","x":"${Es256.x(
            key.publicKey,
        )}","y":"${Es256.y(key.publicKey)}","d":"AAAA"}]}"""
        assertThrows<IllegalArgumentException> { Jwks.parse(withD) }
        val jwks = Jwks.parse(FacePalKeys.jwks(key.jwk("other")))
        assertEquals(setOf(FacePalKeys.KID, "other"), jwks.ids)
    }

    @Test
    fun `device proofs are bound to bank, method and path, with a fresh jti`() {
        val proofs = DeviceProofs(key, "sbka", { 1_765_360_800L })
        val a = Jws.parse(proofs.forRequest("GET", "/v1/payment-requests/${Samples.REQUEST_ID}"), DeviceProofs.TYPE)
        val b = Jws.parse(proofs.forRequest("GET", "/v1/payment-requests/${Samples.REQUEST_ID}"), DeviceProofs.TYPE)
        assertTrue(a.isSignedBy(key.publicKey))
        assertEquals("sbka", a.payload.str("tenant_id"))
        assertEquals("GET", a.payload.str("htm"))
        assertEquals("/v1/payment-requests/${Samples.REQUEST_ID}", a.payload.str("htu"))
        assertEquals(1_765_360_800L, a.payload.long("iat"))
        assertTrue(a.payload.str("jti")!!.length >= 16)
        assertTrue(a.payload.str("jti") != b.payload.str("jti"))
    }

    @Test
    fun `the attestation binding matches the vectors the vault and the iOS SDK share`() {
        val dir = System.getProperty("facepal.contracts") ?: error("facepal.contracts is not set")
        val v = kotlinx.serialization.json.Json.parseToJsonElement(
            File(dir, "examples/attestation-binding.vectors.json").readText(),
        ).jsonObject
        fun s(k: String) = v[k]!!.jsonPrimitive.content
        val challenge = B64.decodeUrl(s("key_attestation_challenge_base64url"))
        assertEquals(s("play_integrity_nonce"), AttestationTokens.androidNonce(s("key_id"), challenge))
        assertEquals(s("app_attest_client_data_hash_base64url"), B64.url(AttestationTokens.iosClientDataHash(s("key_id"))))
    }

    @Test
    fun `attestation tokens carry the chain and the verdict as the vault reads them`() {
        val token = AttestationTokens.playIntegrity(listOf(byteArrayOf(1, 2), byteArrayOf(3)), "eyJ.integrity")
        val o = kotlinx.serialization.json.Json.parseToJsonElement(String(B64.decodeUrl(token))).jsonObject
        assertEquals("""["AQI=","Aw=="]""", o["key_attestation"].toString())
        assertEquals("eyJ.integrity", o.str("integrity_token"))
        assertThrows<IllegalArgumentException> { AttestationTokens.playIntegrity(listOf(byteArrayOf(1)), "t") }
        assertThrows<IllegalArgumentException> { Attestation("safetynet", "t") }
        assertEquals("sandbox.${key.keyId}", AttestationTokens.sandbox(key.keyId))
    }
}
