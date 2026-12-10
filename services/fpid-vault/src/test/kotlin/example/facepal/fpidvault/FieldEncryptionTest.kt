package example.facepal.fpidvault

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.FieldCipher
import example.facepal.crypto.LocalVault
import example.facepal.crypto.VaultUnavailable
import example.facepal.data.LocalPostgres
import example.facepal.fpidvault.enrolment.EvidenceChecker
import example.facepal.fpidvault.enrolment.EvidenceVerdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post
import java.io.File
import java.util.UUID

/**
 * K.7: a database export, as an operator or a thief would get it, shows no readable account or
 * customer reference. The export is a real pg_dump of the service's database after enrolments.
 */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
class FieldEncryptionTest(@Autowired val mvc: MockMvc, @Autowired val mapper: ObjectMapper, @Autowired val cipher: FieldCipher) {
    companion object {
        const val DB = "fpid_vault_dump"

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, DB)
            val vault = LocalVault.transitKey("fpid-vault")
            registry.add("fpid-vault.transit.address") { vault.address }
            registry.add("fpid-vault.transit.token-file") { vault.tokenFile }
            registry.add("fpid-vault.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
            registry.add("fpid-vault.attestation.allow-sandbox") { "true" }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun acceptingEvidence(): EvidenceChecker = EvidenceChecker { _, _ -> EvidenceVerdict(true, null) }
    }

    @Test
    fun `a database dump shows no readable references`() {
        // Distinctive values, so a hit in the dump can only be a leak.
        val secrets = mutableListOf<String>()
        repeat(5) { i ->
            val device = TestDevice()
            val customer = "CUSTREF-${UUID.randomUUID()}"
            val refs = listOf("IBURAQ-ALIAS-${UUID.randomUUID()}", "ACCT-TOKEN-${UUID.randomUUID()}")
            secrets += customer
            secrets += refs
            val body =
                mapOf(
                    "customer_ref" to customer,
                    "idplus_verified" to true,
                    "device" to
                        mapOf(
                            "platform" to if (i % 2 == 0) "android" else "ios",
                            "model" to "Model $i",
                            "os_version" to "16",
                            "sdk_version" to "1.0.0",
                            "public_key" to device.publicKey(),
                            "attestation" to mapOf("type" to "sandbox", "token" to "sandbox.${device.keyId}"),
                        ),
                    "liveness_evidence" to "eyJ2ZXIiOjF9",
                    "consent" to mapOf(
                        "accepted_at" to "2026-12-09T10:00:00Z",
                        "wording_version" to "consent-1",
                        "app_version" to "5.12.0",
                    ),
                    "accounts" to
                        listOf(
                            mapOf("type" to "iburaq_alias", "reference" to refs[0], "default" to true),
                            mapOf("type" to "account_token", "reference" to refs[1]),
                        ),
                    "limits" to mapOf("per_payment" to "500.00", "per_day" to "2000.00", "currency" to "ILS"),
                )
            mvc.post("/v1/enrolments") {
                header("X-FacePal-Tenant", "sbka")
                header("Idempotency-Key", UUID.randomUUID().toString())
                contentType = MediaType.APPLICATION_JSON
                content = mapper.writeValueAsString(body)
            }.andExpect { status { isCreated() } }
        }

        val dump = LocalPostgres.dump(DB)
        assertTrue(dump.contains("INSERT INTO public.accounts"), "the dump holds the accounts table")
        val leaks = secrets.filter { dump.contains(it) || dump.contains(it.substringAfter('-')) }
        assertEquals(emptyList<String>(), leaks, "plaintext references in the database dump")
        // Every stored reference is Transit output: per FPID two account references and one
        // customer reference (ciphertext) plus the customer lookup hash (HMAC).
        val transit = Regex("vault:v1:[A-Za-z0-9+/=]+").findAll(dump).count()
        assertEquals(5 * (2 + 1 + 1), transit, "every reference encrypted")
    }

    @Test
    fun `a ciphertext moved to another customer's row does not decrypt`() {
        val c = cipher.encrypt("acct_tok_A1", "sbka/fp_A")
        assertEquals("acct_tok_A1", cipher.decrypt(c, "sbka/fp_A"))
        assertThrows<VaultUnavailable> { cipher.decrypt(c, "sbka/fp_B") }
        assertThrows<VaultUnavailable> { cipher.decrypt(c, "sbkb/fp_A") }
    }

    @Test
    fun `lookup hashes are keyed and stable`() {
        val a = cipher.hmac("customer\u0000sbka\u0000c-1")
        assertEquals(a, cipher.hmac("customer\u0000sbka\u0000c-1"))
        assertTrue(a.startsWith("vault:v1:"))
        assertTrue(a != cipher.hmac("customer\u0000sbkb\u0000c-1"))
    }
}
