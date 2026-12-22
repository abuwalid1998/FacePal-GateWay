package example.facepal.fpidvault

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.ECKey
import example.facepal.crypto.LocalVault
import example.facepal.crypto.TestKeys
import example.facepal.data.LocalPostgres
import example.facepal.fpidvault.cards.Cards
import example.facepal.fpidvault.cards.Tokenised
import example.facepal.fpidvault.enrolment.EvidenceChecker
import example.facepal.fpidvault.enrolment.EvidenceVerdict
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.security.interfaces.ECPublicKey
import java.util.UUID

/** The trust engine's evidence check, scripted per test. */
class ScriptedEvidence : EvidenceChecker {
    var answer: EvidenceVerdict = EvidenceVerdict(true, null)

    override fun check(tenantId: String, livenessEvidence: String) = answer
}

/** A device key generated now; the private half never leaves the test. */
class TestDevice {
    val jwk: ECKey = ECKey.Builder(Curve.P_256, TestKeys.p256().public as ECPublicKey).build()
    val keyId: String = jwk.computeThumbprint().toString()

    fun publicKey(): Map<String, Any> = mapOf("kty" to "EC", "crv" to "P-256", "x" to jwk.x.toString(), "y" to jwk.y.toString())
}

@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
class ApplicationTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val evidence: ScriptedEvidence,
    @Autowired val tokens: ScriptedTokenService,
    @Autowired val cards: Cards,
) {
    companion object {
        const val DB = "fpid_vault_app"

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
        fun scriptedEvidence() = ScriptedEvidence()

        @Bean
        @Primary
        fun scriptedTokenService() = ScriptedTokenService()
    }

    @BeforeEach
    fun reset() {
        evidence.answer = EvidenceVerdict(true, null)
        tokens.reset()
    }

    fun customer() = "cust-" + UUID.randomUUID()

    fun enrolment(
        device: TestDevice = TestDevice(),
        customerRef: String = customer(),
        fpid: String? = null,
        accounts: List<Map<String, Any>> = listOf(
            mapOf(
                "type" to "iburaq_alias",
                "reference" to "alias-${UUID.randomUUID()}",
                "default" to true,
            ),
        ),
        attestation: Map<String, Any> = mapOf("type" to "sandbox", "token" to "sandbox.${device.keyId}"),
        idplus: Boolean = true,
        extra: Map<String, Any> = emptyMap(),
    ): Map<String, Any> {
        val body =
            mutableMapOf(
                "customer_ref" to customerRef,
                "idplus_verified" to idplus,
                "device" to
                    mapOf(
                        "platform" to "android",
                        "model" to "Pixel 9",
                        "os_version" to "16",
                        "sdk_version" to "1.0.0",
                        "public_key" to device.publicKey(),
                        "key_storage" to "strongbox",
                        "attestation" to attestation,
                    ),
                "liveness_evidence" to "eyJ2ZXIiOjF9",
                "consent" to
                    mapOf("accepted_at" to "2026-12-09T10:00:00Z", "wording_version" to "consent-ar-en-1.0", "app_version" to "5.12.0"),
                "accounts" to accounts,
                "limits" to mapOf("per_payment" to "500.00", "per_day" to "2000.00", "currency" to "ILS"),
            )
        fpid?.let { body["fpid"] = it }
        body.putAll(extra)
        return body
    }

    fun enrol(body: Map<String, Any>, tenant: String = "sbka", key: String = UUID.randomUUID().toString()): ResultActionsDsl =
        mvc.post("/v1/enrolments") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }

    fun json(r: ResultActionsDsl): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    fun revoke(deviceId: String, tenant: String = "sbka", reason: String = "lost_or_stolen") =
        mvc.post("/v1/devices/$deviceId/revocations") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"$reason"}"""
        }

    fun lookup(keyId: String) = mvc.get("/internal/v1/devices/by-key/$keyId")

    fun events(aggregate: String): List<String> = jdbc
        .sql("SELECT event_type FROM outbox WHERE aggregate_id = :a AND topic = 'facepal.device.v1' ORDER BY created_at, id")
        .param("a", aggregate)
        .query(String::class.java)
        .list()

    @Test
    fun `enrolment creates an FPID and an active device keyed by its thumbprint`() {
        val device = TestDevice()
        val key = UUID.randomUUID().toString()
        val body = enrolment(device)
        val first = enrol(body, key = key).andExpect { status { isCreated() } }
        val r = json(first)
        assertTrue(Regex("^fp_[0-9A-HJKMNP-TV-Z]{26}$").matches(r["fpid"].asText()))
        assertEquals("READY", r["status"].asText())
        assertEquals(device.keyId, r["device"]["key_id"].asText())
        assertEquals("ACTIVE", r["device"]["status"].asText())
        // A repeat with the same Idempotency-Key gets the first answer, not a second device.
        val again = json(enrol(body, key = key).andExpect { status { isCreated() } })
        assertEquals(r, again)
        assertEquals(listOf("DEVICE_ENROLLED"), events(r["fpid"].asText()))
        val payload = jdbc.sql(
            "SELECT payload FROM outbox WHERE aggregate_id = :a",
        ).param("a", r["fpid"].asText()).query(String::class.java).single()
        assertFalse(payload.contains("alias-") || payload.contains("cust-"), "events carry no references")
    }

    @Test
    fun `the trust engine lookup returns the public key and decrypted references in the shape it reads`() {
        val device = TestDevice()
        val accounts =
            listOf(
                mapOf("type" to "account_token", "reference" to "acct_tok_second"),
                mapOf("type" to "iburaq_alias", "reference" to "alias_first", "default" to true, "label" to "Current account 1234"),
            )
        val fpid = json(enrol(enrolment(device, accounts = accounts)).andExpect { status { isCreated() } })["fpid"].asText()
        val r = json(lookup(device.keyId).andExpect { status { isOk() } })
        assertEquals(
            setOf("device_id", "key_id", "tenant_id", "fpid", "status", "public_jwk", "account_refs", "limits"),
            r.fieldNames().asSequence().toSet(),
        )
        assertEquals("sbka", r["tenant_id"].asText())
        assertEquals(fpid, r["fpid"].asText())
        assertEquals("ACTIVE", r["status"].asText())
        assertEquals(listOf("alias_first", "acct_tok_second"), r["account_refs"].map { it.asText() })
        assertEquals("""{"per_payment":"500.00","per_day":"2000.00","currency":"ILS"}""", r["limits"].toString())
        assertEquals(setOf("kty", "crv", "x", "y"), r["public_jwk"].fieldNames().asSequence().toSet())
        assertEquals(device.keyId, ECKey.parse(mapper.writeValueAsString(r["public_jwk"])).computeThumbprint().toString())
        lookup("no-such-key").andExpect { status { isNotFound() } }

        // The router's lookup: the key and its status, never a reference.
        val edge = json(mvc.get("/internal/v1/devices/by-key/${device.keyId}/public").andExpect { status { isOk() } })
        assertEquals(setOf("device_id", "key_id", "tenant_id", "status", "public_jwk"), edge.fieldNames().asSequence().toSet())
        assertEquals("ACTIVE", edge["status"].asText())
        mvc.get("/internal/v1/devices/by-key/no-such-key/public").andExpect { status { isNotFound() } }
    }

    @Test
    fun `a second device joins the customer's FPID only when the bank names it`() {
        val customer = customer()
        val fpid = json(enrol(enrolment(customerRef = customer)).andExpect { status { isCreated() } })["fpid"].asText()
        enrol(enrolment(customerRef = customer)).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("FPID_EXISTS") }
        }
        val second = TestDevice()
        val r = json(enrol(enrolment(second, customerRef = customer, fpid = fpid)).andExpect { status { isCreated() } })
        assertEquals(fpid, r["fpid"].asText())
        assertEquals(fpid, json(lookup(second.keyId))["fpid"].asText())
        // Another customer of the same bank cannot attach a device to this FPID.
        enrol(enrolment(customerRef = customer(), fpid = fpid)).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("FPID_CUSTOMER_MISMATCH") }
        }
        // Nor can another bank.
        enrol(enrolment(customerRef = customer, fpid = fpid), tenant = "sbkb").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("FPID_NOT_FOUND") }
        }
    }

    @Test
    fun `a device key enrols once`() {
        val device = TestDevice()
        enrol(enrolment(device)).andExpect { status { isCreated() } }
        enrol(enrolment(device)).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DEVICE_ALREADY_ENROLLED") }
        }
    }

    @Test
    fun `refusals name the failed check`() {
        enrol(enrolment(idplus = false)).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("IDENTITY_NOT_VERIFIED") }
        }
        enrol(enrolment(attestation = mapOf("type" to "sandbox", "token" to "sandbox.someone-else"))).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("ATTESTATION_FAILED") }
        }
        enrol(enrolment(attestation = mapOf("type" to "play_integrity", "token" to "eyJhbGciOi.x.y"))).andExpect {
            status { isForbidden() }
            // Sandbox banks register no Play app, so a Play Integrity token has nothing to match.
            jsonPath("$.code") { value("ATTESTATION_NOT_ALLOWED") }
        }
        evidence.answer = EvidenceVerdict(false, "EVIDENCE_LIVENESS_LOW")
        enrol(enrolment()).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("EVIDENCE_LIVENESS_LOW") }
        }
        evidence.answer = EvidenceVerdict(true, null)
        enrol(enrolment(), tenant = "nosuchbank").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("TENANT_UNKNOWN") }
        }
    }

    @Test
    fun `bodies outside the contract are refused`() {
        val device = TestDevice()
        // A private key member is an unknown field: the contract's public key has no d.
        val withPrivate = enrolment(device).toMutableMap()

        @Suppress("UNCHECKED_CAST")
        val dev = (withPrivate["device"] as Map<String, Any>).toMutableMap()
        dev["public_key"] = device.publicKey() + ("d" to "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
        withPrivate["device"] = dev
        enrol(withPrivate).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        enrol(enrolment(extra = mapOf("face_template" to "AAAA"))).andExpect { status { isBadRequest() } }
        enrol(enrolment(accounts = listOf(mapOf("type" to "account_token", "reference" to "4111 1111 1111 1111")))).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("CARD_NUMBER_REFUSED") }
        }
        val offCurve = enrolment(device).toMutableMap()

        @Suppress("UNCHECKED_CAST")
        val dev2 = (offCurve["device"] as Map<String, Any>).toMutableMap()
        dev2["public_key"] = device.publicKey() + ("y" to device.jwk.x.toString())
        offCurve["device"] = dev2
        enrol(offCurve).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("PUBLIC_KEY_INVALID") }
        }
        enrol(enrolment(extra = mapOf("limits" to mapOf("per_payment" to "500", "per_day" to "2000.00", "currency" to "ILS")))).andExpect {
            status { isBadRequest() }
        }
    }

    @Test
    fun `CU-04 an enrolment above the bank's limits or the iBURAQ caps is refused and stores nothing`() {
        fun limits(pp: String, pd: String, cur: String) = mapOf("limits" to mapOf("per_payment" to pp, "per_day" to pd, "currency" to cur))
        val device = TestDevice()
        for (
        (extra, code) in listOf(
            limits("1000.01", "4000.00", "ILS") to "LIMIT_ABOVE_IBURAQ_CAP",
            limits("1000.00", "4000.01", "ILS") to "LIMIT_ABOVE_IBURAQ_CAP",
            limits("1500.00", "1500.00", "JOD") to "LIMIT_ABOVE_BANK_LIMIT",
            limits("10.00", "20.00", "GBP") to "LIMIT_CURRENCY_NOT_SUPPORTED",
        )
        ) {
            enrol(enrolment(device, extra = extra)).andExpect {
                status { isUnprocessableEntity() }
                jsonPath("$.code") { value(code) }
            }
        }
        lookup(device.keyId).andExpect { status { isNotFound() } }

        // At the ceiling exactly it passes, and a second device of the FPID meets the same check.
        val customer = customer()
        val atCeiling = enrolment(device, customer, extra = limits("1000.00", "4000.00", "ILS"))
        val fpid = json(enrol(atCeiling).andExpect { status { isCreated() } })["fpid"].asText()
        enrol(enrolment(TestDevice(), customer, fpid, extra = limits("2000.00", "4000.00", "ILS"))).andExpect {
            status { isUnprocessableEntity() }
        }
    }

    @Test
    fun `revoking a device makes the next lookup show it revoked within a second`() {
        val device = TestDevice()
        val deviceId = json(enrol(enrolment(device)).andExpect { status { isCreated() } })["device"]["id"].asText()
        revoke(deviceId, tenant = "sbkb").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("DEVICE_NOT_FOUND") }
        }
        val started = System.nanoTime()
        val r = json(revoke(deviceId).andExpect { status { isOk() } })
        val seen = json(lookup(device.keyId))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("REVOKED", r["status"].asText())
        assertTrue(r.has("revoked_at"))
        assertEquals("REVOKED", seen["status"].asText())
        assertEquals(0, seen["account_refs"].size(), "a revoked device gets no references")
        assertTrue(elapsedMs < 1000, "revocation visible after $elapsedMs ms")
        // Revoking again answers the same and adds no event.
        revoke(deviceId).andExpect { status { isOk() } }
        val fpid = seen["fpid"].asText()
        assertEquals(listOf("DEVICE_ENROLLED", "DEVICE_REVOKED"), events(fpid))
        revoke(deviceId, reason = "lost").andExpect { status { isBadRequest() } }
    }

    @Test
    fun `switching off deletes references, revokes devices and withdraws consent`() {
        val customer = customer()
        val device = TestDevice()
        val fpid = json(enrol(enrolment(device, customerRef = customer)).andExpect { status { isCreated() } })["fpid"].asText()
        mvc.delete("/v1/fpids/$fpid") { header("X-FacePal-Tenant", "sbkb") }.andExpect { status { isNotFound() } }
        mvc.delete("/v1/fpids/$fpid") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isNoContent() } }
        mvc.delete("/v1/fpids/$fpid") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isNoContent() } }
        assertEquals(0, jdbc.sql("SELECT count(*) FROM accounts WHERE fpid = :f").param("f", fpid).query(Int::class.java).single())
        val row =
            jdbc.sql("SELECT status, customer_ref_enc, customer_ref_hmac FROM fpids WHERE id = :f").param("f", fpid).query { rs, _ ->
                listOf(rs.getString(1), rs.getString(2), rs.getString(3))
            }.single()
        assertEquals(listOf("SWITCHED_OFF", null, null), row)
        assertEquals("REVOKED", json(lookup(device.keyId))["status"].asText())
        assertEquals("REVOKED", json(mvc.get("/internal/v1/devices/by-key/${device.keyId}/public"))["status"].asText())
        val withdrawn = jdbc.sql("SELECT count(*) FROM consents WHERE fpid = :f AND withdrawn_at IS NULL").param("f", fpid)
        assertEquals(0, withdrawn.query(Int::class.java).single())
        assertEquals(listOf("DEVICE_ENROLLED", "FPID_SWITCHED_OFF"), events(fpid))
        // The customer may enrol again later; they get a new FPID.
        val again = json(enrol(enrolment(customerRef = customer)).andExpect { status { isCreated() } })["fpid"].asText()
        assertNotEquals(fpid, again)
    }

    @Test
    fun `tenant service reads tenants`() {
        mvc.get("/internal/v1/tenants/sbkc").andExpect {
            status { isOk() }
            jsonPath("$.id") { value("sbkc") }
            jsonPath("$.synthetic") { value(true) }
            jsonPath("$.suspended") { value(false) }
        }
        mvc.get("/internal/v1/tenants/nosuchbank").andExpect { status { isNotFound() } }
    }

    @Test
    fun `writes need an Idempotency-Key`() {
        mvc.post("/v1/enrolments") {
            header("X-FacePal-Tenant", "sbka")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(enrolment())
        }.andExpect { status { isBadRequest() } }
    }

    fun linkCard(
        fpid: String,
        tenant: String = "sbka",
        key: String = UUID.randomUUID().toString(),
        body: Map<String, Any> = mapOf(
            "scheme" to "visa",
            "provisioning_payload" to "eyJhbGciOiJSU0EtT0FFUC0yNTYifQ.opaque",
            "label" to "Visa 1111",
        ),
    ) = mvc.post("/v1/fpids/$fpid/cards") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(body)
    }

    fun unlinkCard(fpid: String, card: String, tenant: String = "sbka", key: String = UUID.randomUUID().toString()) =
        mvc.delete("/v1/fpids/$fpid/cards/$card") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
        }

    fun pendingDeletions(fpid: String) =
        jdbc.sql("SELECT count(*) FROM card_deletions WHERE fpid = :f").param("f", fpid).query(Int::class.java).single()

    @Test
    fun `a linked card becomes one of the FPID's accounts, named by its card reference`() {
        val device = TestDevice()
        val fpid = json(enrol(enrolment(device)).andExpect { status { isCreated() } })["fpid"].asText()
        val key = UUID.randomUUID().toString()
        val r = json(linkCard(fpid, key = key).andExpect { status { isCreated() } })
        val card = r["card_ref"].asText()
        assertTrue(Regex("^ctr_[0-9A-HJKMNP-TV-Z]{26}$").matches(card))
        assertEquals("visa", r["scheme"].asText())
        assertEquals("1111", r["last4"].asText())
        assertEquals("ACTIVE", r["status"].asText())
        assertEquals("2029-11", r["token_expires"].asText())
        assertEquals(r, json(linkCard(fpid, key = key).andExpect { status { isCreated() } })) // a repeat
        // The phone may now sign the card as its source: the trust engine sees the reference.
        assertTrue(json(lookup(device.keyId))["account_refs"].map { it.asText() }.contains(card))
        val stored = jdbc.sql("SELECT reference_enc FROM accounts WHERE fpid = :f AND type = 'network_token'").param("f", fpid)
            .query(String::class.java).single()
        assertTrue(stored.startsWith("vault:v1:") && !stored.contains(card), "the card reference is encrypted")
    }

    @Test
    fun `adding a device keeps the FPID's cards`() {
        val customer = customer()
        val fpid = json(enrol(enrolment(customerRef = customer)).andExpect { status { isCreated() } })["fpid"].asText()
        val card = json(linkCard(fpid).andExpect { status { isCreated() } })["card_ref"].asText()
        val second = TestDevice()
        enrol(enrolment(second, customerRef = customer, fpid = fpid)).andExpect { status { isCreated() } }
        assertTrue(json(lookup(second.keyId))["account_refs"].map { it.asText() }.contains(card))
    }

    @Test
    fun `card links are refused for other banks, card numbers and scheme refusals`() {
        val fpid = json(enrol(enrolment()).andExpect { status { isCreated() } })["fpid"].asText()
        linkCard(fpid, tenant = "sbkb").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("FPID_NOT_FOUND") }
        }
        linkCard(fpid, body = mapOf("scheme" to "visa", "provisioning_payload" to "4111111111111111")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("CARD_NUMBER_REFUSED") }
        }
        linkCard(fpid, body = mapOf("scheme" to "amex", "provisioning_payload" to "x")).andExpect { status { isBadRequest() } }
        linkCard(fpid, body = mapOf("scheme" to "visa", "provisioning_payload" to "x", "pan" to "1")).andExpect {
            status { isBadRequest() }
        }
        tokens.refuse = Tokenised.Refused(422, """{"code":"CARD_NOT_ELIGIBLE","status":422}""")
        val key = UUID.randomUUID().toString()
        linkCard(fpid, key = key).andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("CARD_NOT_ELIGIBLE") }
        }
        tokens.refuse = null
        linkCard(fpid, key = key).andExpect { status { isUnprocessableEntity() } } // remembered
        tokens.down = true
        val retry = UUID.randomUUID().toString()
        linkCard(fpid, key = retry).andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("SCHEME_UNAVAILABLE") }
        }
        tokens.down = false
        linkCard(fpid, key = retry).andExpect { status { isCreated() } } // not remembered: the retry links
        // Enrolment cannot add cards, nor anything that looks like a card reference.
        enrol(enrolment(accounts = listOf(mapOf("type" to "network_token", "reference" to "tok_1")))).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("CARDS_ARE_LINKED_SEPARATELY") }
        }
        enrol(enrolment(accounts = listOf(mapOf("type" to "account_token", "reference" to "ctr_01JF8Q2K9D4X7M5N3P2R6S8T0A")))).andExpect {
            status { isBadRequest() }
        }
    }

    @Test
    fun `unlinking stops the card at once and deletes it at the token service, retrying until it answers`() {
        val device = TestDevice()
        val fpid = json(enrol(enrolment(device)).andExpect { status { isCreated() } })["fpid"].asText()
        val card = json(linkCard(fpid).andExpect { status { isCreated() } })["card_ref"].asText()
        unlinkCard(fpid, card, tenant = "sbkb").andExpect { status { isNotFound() } }
        unlinkCard(fpid, "ctr_01JF8Q2K9D4X7M5N3P2R6S8T0A").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("CARD_NOT_FOUND") }
        }
        tokens.down = true
        val key = UUID.randomUUID().toString()
        unlinkCard(fpid, card, key = key).andExpect { status { isNoContent() } }
        unlinkCard(fpid, card, key = key).andExpect { status { isNoContent() } } // a repeat
        assertFalse(json(lookup(device.keyId))["account_refs"].map { it.asText() }.contains(card))
        assertEquals(1, pendingDeletions(fpid))
        tokens.down = false
        jdbc.sql("UPDATE card_deletions SET due_at = now() WHERE fpid = :f").param("f", fpid).update()
        cards.drain()
        assertEquals(0, pendingDeletions(fpid))
        assertTrue(tokens.deleted.contains(card))
    }

    @Test
    fun `switching off deletes every linked card`() {
        val fpid = json(enrol(enrolment()).andExpect { status { isCreated() } })["fpid"].asText()
        val a = json(linkCard(fpid).andExpect { status { isCreated() } })["card_ref"].asText()
        val b = json(
            linkCard(fpid, body = mapOf("scheme" to "mastercard", "provisioning_payload" to "PAR0123", "default" to true))
                .andExpect { status { isCreated() } },
        )["card_ref"].asText()
        mvc.delete("/v1/fpids/$fpid") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isNoContent() } }
        assertTrue(tokens.deleted.containsAll(listOf(a, b)))
        assertEquals(0, pendingDeletions(fpid))
        linkCard(fpid).andExpect { status { isNotFound() } }
    }
}
