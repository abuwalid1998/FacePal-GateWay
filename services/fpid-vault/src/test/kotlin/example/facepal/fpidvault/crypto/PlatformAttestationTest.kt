package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.fpidvault.crypto.AttestationFixtures.APP_ID
import example.facepal.fpidvault.crypto.AttestationFixtures.NOW
import example.facepal.fpidvault.crypto.AttestationFixtures.PACKAGE
import example.facepal.fpidvault.crypto.AttestationFixtures.SIGNING_DIGEST
import example.facepal.fpidvault.enrolment.AttestationResult
import example.facepal.fpidvault.tenants.AndroidApp
import example.facepal.fpidvault.tenants.IosApp
import example.facepal.fpidvault.tenants.Tenant
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.ZoneOffset
import java.util.Base64

/** The token formats the SDKs write (ADR-0020), end to end through the composite verifier. */
class PlatformAttestationTest {
    private val googleRoot = AttestationFixtures.root("Test Google Root")
    private val appleRoot = AttestationFixtures.root("Test Apple Root")
    private val integrity = AttestationFixtures.IntegrityKeys()
    private val bank = Tenant(
        "livebank",
        "Live Bank",
        synthetic = false,
        suspended = false,
        cell = "cell-01",
        android = AndroidApp(PACKAGE, setOf(SIGNING_DIGEST)),
        ios = IosApp(APP_ID, allowDevelopment = true),
    )
    private val sandboxBank = bank.copy(id = "sbka", synthetic = true)

    private fun verifier(allowSandbox: Boolean = false, keys: IntegrityKeys = IntegrityKeys { integrity.keys }) = PlatformAttestation(
        android = AndroidKeyAttestation(listOf(googleRoot.cert.publicKey)) { false },
        playIntegrity = PlayIntegrity(),
        integrityKeys = keys,
        appAttest = AppAttest(appleRoot.cert.publicKey),
        allowSandbox = allowSandbox,
        clock = Clock.fixed(NOW, ZoneOffset.UTC),
    )

    private fun token(body: Map<String, Any>) =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ObjectMapper().writeValueAsBytes(body))

    private fun androidToken(chain: AttestationFixtures.AndroidChain, nonce: String) = token(
        mapOf(
            "key_attestation" to chain.chain.map { Base64.getEncoder().encodeToString(it.encoded) },
            "integrity_token" to AttestationFixtures.integrityToken(AttestationFixtures.verdict(nonce), integrity),
        ),
    )

    @Test
    fun `an Android enrolment with key attestation and a bound Play verdict passes`() {
        val chain = AttestationFixtures.android(AttestationFixtures.Android(attestationLevel = 2, keyMintLevel = 2), googleRoot)
        val kid = AttestationFixtures.thumbprint(chain.device)
        val result = verifier().verify(
            "play_integrity",
            androidToken(chain, PlatformAttestation.androidNonce(kid, chain.challenge)),
            kid,
            bank,
        )
        assertEquals(AttestationResult.Passed("play_integrity", "strongbox"), result)
    }

    @Test
    fun `a Play verdict not bound to the key attestation is refused`() {
        val chain = AttestationFixtures.android(AttestationFixtures.Android(), googleRoot)
        val kid = AttestationFixtures.thumbprint(chain.device)
        val unbound = PlatformAttestation.androidNonce(kid, ByteArray(32))
        val r = verifier().verify("play_integrity", androidToken(chain, unbound), kid, bank)
        assertEquals(AttestationResult.Refused("ATTESTATION_FAILED", "the verdict does not vouch for this key"), r)
    }

    @Test
    fun `a key attestation for another key is refused`() {
        val chain = AttestationFixtures.android(AttestationFixtures.Android(), googleRoot)
        val someoneElse = AttestationFixtures.thumbprint(AttestationFixtures.ec())
        val r = verifier().verify(
            "play_integrity",
            androidToken(chain, PlatformAttestation.androidNonce(someoneElse, chain.challenge)),
            someoneElse,
            bank,
        )
        assertEquals(AttestationResult.Refused("ATTESTATION_FAILED", "the key attestation is for another key"), r)
    }

    @Test
    fun `a bank without its app or keys registered cannot take that platform`() {
        val r = verifier().verify("play_integrity", token(mapOf()), "kid", bank.copy(android = null))
        assertEquals("ATTESTATION_NOT_ALLOWED", (r as AttestationResult.Refused).code)
        val r2 = verifier(keys = IntegrityKeys { null }).verify("play_integrity", token(mapOf()), "kid", bank)
        assertEquals("ATTESTATION_UNSUPPORTED", (r2 as AttestationResult.Refused).code)
        val r3 = verifier().verify("app_attest", token(mapOf()), "kid", bank.copy(ios = null))
        assertEquals("ATTESTATION_NOT_ALLOWED", (r3 as AttestationResult.Refused).code)
    }

    @Test
    fun `an iOS enrolment bound to the key passes`() {
        val kid = AttestationFixtures.thumbprint(AttestationFixtures.ec())
        val a = AttestationFixtures.apple(PlatformAttestation.iosClientDataHash(kid), root = appleRoot)
        val t = token(
            mapOf(
                "key_id" to Base64.getEncoder().encodeToString(a.keyId),
                "attestation" to Base64.getEncoder().encodeToString(a.attestation),
            ),
        )
        assertEquals(AttestationResult.Passed("app_attest", "secure_enclave"), verifier().verify("app_attest", t, kid, bank))
        val other = AttestationFixtures.thumbprint(AttestationFixtures.ec())
        assertEquals("ATTESTATION_FAILED", (verifier().verify("app_attest", t, other, bank) as AttestationResult.Refused).code)
    }

    @Test
    fun `development App Attest only for sandbox banks even if a live bank's file allows it`() {
        val kid = AttestationFixtures.thumbprint(AttestationFixtures.ec())
        val a = AttestationFixtures.apple(
            PlatformAttestation.iosClientDataHash(kid),
            AttestationFixtures.Apple(aaguid = AppAttest.DEVELOPMENT),
            appleRoot,
        )
        val t = token(
            mapOf(
                "key_id" to Base64.getEncoder().encodeToString(a.keyId),
                "attestation" to Base64.getEncoder().encodeToString(a.attestation),
            ),
        )
        assertEquals("ATTESTATION_FAILED", (verifier().verify("app_attest", t, kid, bank) as AttestationResult.Refused).code)
        assertEquals(AttestationResult.Passed("app_attest", "secure_enclave"), verifier().verify("app_attest", t, kid, sandboxBank))
    }

    @Test
    fun `sandbox attestations need a sandbox bank and a deployment that allows them`() {
        assertEquals(
            AttestationResult.Passed("sandbox", null),
            verifier(allowSandbox = true).verify("sandbox", "sandbox.kid", "kid", sandboxBank),
        )
        assertEquals(
            "ATTESTATION_NOT_ALLOWED",
            (verifier(allowSandbox = false).verify("sandbox", "sandbox.kid", "kid", sandboxBank) as AttestationResult.Refused).code,
        )
        assertEquals(
            "ATTESTATION_NOT_ALLOWED",
            (verifier(allowSandbox = true).verify("sandbox", "sandbox.kid", "kid", bank) as AttestationResult.Refused).code,
        )
        assertEquals(
            "ATTESTATION_FAILED",
            (verifier(allowSandbox = true).verify("sandbox", "sandbox.other", "kid", sandboxBank) as AttestationResult.Refused).code,
        )
    }

    @Test
    fun `unreadable tokens and unknown types are refused`() {
        assertEquals("ATTESTATION_FAILED", (verifier().verify("play_integrity", "%%%", "kid", bank) as AttestationResult.Refused).code)
        assertEquals("ATTESTATION_FAILED", (verifier().verify("safetynet", "x", "kid", bank) as AttestationResult.Refused).code)
        assertEquals(
            "ATTESTATION_FAILED",
            (verifier().verify("app_attest", token(mapOf("key_id" to "***")), "kid", bank) as AttestationResult.Refused).code,
        )
    }

    @Test
    fun `the binding matches the vectors the SDKs share`() {
        val root = System.getProperty("facepal.root") ?: "../.."
        val v = ObjectMapper().readTree(java.io.File(root, "contracts/examples/attestation-binding.vectors.json"))
        val kid = v["key_id"].asText()
        val challenge = Base64.getUrlDecoder().decode(v["key_attestation_challenge_base64url"].asText())
        assertEquals(v["play_integrity_nonce"].asText(), PlatformAttestation.androidNonce(kid, challenge))
        assertEquals(
            v["app_attest_client_data_hash_base64url"].asText(),
            Base64.getUrlEncoder().withoutPadding().encodeToString(PlatformAttestation.iosClientDataHash(kid)),
        )
    }

    @Test
    fun `the status list parses Google's format`() {
        val list = HttpStatusList.parse("""{"entries":{"0aBc12":{"status":"REVOKED"},"ff":{"status":"SUSPENDED"}}}""")
        assertEquals(setOf("abc12", "ff"), list)
    }

    @Test
    fun `the bundled Google roots load`() {
        assertEquals(2, TrustAnchors.googleRoots(TrustAnchors.classpath("/attestation/google-hardware-attestation-roots.json")).size)
    }
}
