package example.facepal.paymentrequest

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.AccountFingerprint
import example.facepal.crypto.JwsSigner
import example.facepal.crypto.StrictJws
import example.facepal.crypto.TestKeys
import example.facepal.data.LocalPostgres
import example.facepal.kit.ApiProblem
import example.facepal.paymentrequest.engine.Handoff
import example.facepal.paymentrequest.engine.TransactionEngine
import example.facepal.paymentrequest.risk.FaceCheckFailure
import example.facepal.paymentrequest.risk.RiskAssessment
import example.facepal.paymentrequest.risk.RiskEngine
import example.facepal.paymentrequest.risk.RiskRequest
import example.facepal.paymentrequest.trust.CustomerLimits
import example.facepal.paymentrequest.trust.FaceCheckSummary
import example.facepal.paymentrequest.trust.TrustEngine
import example.facepal.paymentrequest.trust.VerificationRequest
import example.facepal.paymentrequest.trust.VerificationResult
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

class TestClock(var now: Instant) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now
}

/** A trust engine whose answer each test chooses; it records what it was asked. */
class ScriptedTrustEngine : TrustEngine {
    val calls = CopyOnWriteArrayList<VerificationRequest>()
    var answer: (VerificationRequest) -> VerificationResult = { accept(it) }

    override fun verify(idempotencyKey: String, request: VerificationRequest): VerificationResult {
        calls += request
        return answer(request)
    }

    companion object {
        fun accept(r: VerificationRequest) = if (r.request.status != "CREATED") {
            VerificationResult("REFUSED", code = "REQUEST_NOT_PENDING")
        } else {
            VerificationResult(
                "ACCEPTED",
                deviceId = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B",
                keyId = "key-dev-1",
                fpid = "fp_01JF8Q2K9D4X7M5N3P2R6S8T0C",
                sourceAccountRef = "acct_tok_A1",
                stepUp = false,
                faceCheck = FaceCheckSummary(
                    BigDecimal("0.97"),
                    BigDecimal("0.99"),
                    BigDecimal("0.81"),
                    BigDecimal("0.02"),
                    "facereader-2026.11",
                    "1.0.0",
                    "Pixel 9",
                    "15",
                    rppgPulse = true,
                    cameraIntegrity = "real",
                    attestation = "passed",
                    rooted = false,
                    durationsMs = mapOf("capture" to 400L, "match" to 120L),
                    settingsVersion = 3,
                ),
            )
        }
    }
}

/** The transaction engine; it records each hand-over and can be made to fail. */
class ScriptedEngine : TransactionEngine {
    val handoffs = CopyOnWriteArrayList<Handoff>()
    var down = false

    override fun handOver(h: Handoff) {
        if (down) throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_UNAVAILABLE", "the payment could not be started; try again")
        handoffs += h
    }
}

/** The risk engine; each test picks the verdict. It records scorings and reported failures. */
class ScriptedRisk : RiskEngine {
    val calls = CopyOnWriteArrayList<RiskRequest>()
    val failures = CopyOnWriteArrayList<FaceCheckFailure>()
    var answer: (RiskRequest) -> RiskAssessment = { verdict(it, 12, "LOW", "APPROVE") }
    var down = false

    override fun score(idempotencyKey: String, request: RiskRequest): RiskAssessment {
        if (down) throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "RISK_UNAVAILABLE", "the payment could not be checked; try again")
        calls += request
        return answer(request)
    }

    override fun recordFaceCheckFailure(idempotencyKey: String, failure: FaceCheckFailure) {
        if (down) error("risk engine down")
        failures += failure
    }

    companion object {
        fun verdict(r: RiskRequest, score: Int, band: String, action: String, decline: String? = null, holdUntil: Instant? = null) =
            RiskAssessment(
                paymentId = r.paymentId,
                tenantId = r.tenantId,
                score = score,
                band = band,
                action = action,
                declineCode = decline,
                holdUntil = holdUntil,
                modelVersion = "lgbm-test",
                rulesVersion = "rules/1+sbkc.000000",
            )
    }
}

@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "payment-request.signing.provider=test"])
@AutoConfigureMockMvc
class ApplicationTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val clock: TestClock,
    @Autowired val trust: ScriptedTrustEngine,
    @Autowired val engine: ScriptedEngine,
    @Autowired val risk: ScriptedRisk,
) {
    companion object {
        val linkKey = TestKeys.signer("link-test-1")

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "payment_request_test")
            r.add("payment-request.merchants-file") {
                File(System.getProperty("facepal.root") ?: "../..", "sim/seed/data/merchants.yaml").path
            }
            r.add("payment-request.tenants-dir") { File(System.getProperty("facepal.root") ?: "../..", "tenants").path }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun testClock() = TestClock(Instant.parse("2026-12-09T17:41:55.123Z"))

        @Bean
        @Primary
        fun scriptedTrust() = ScriptedTrustEngine()

        @Bean
        @Primary
        fun scriptedEngine() = ScriptedEngine()

        @Bean
        @Primary
        fun scriptedRisk() = ScriptedRisk()

        @Bean
        fun testLinkKey(): JwsSigner = linkKey

        @Bean
        fun testPublicKeys() = PublicKeys { listOf(linkKey.publicJwk) }
    }

    private val mapper = ObjectMapper()

    @BeforeEach
    fun reset() {
        clock.now = Instant.parse("2026-12-09T17:41:55.123Z")
        trust.calls.clear()
        trust.answer = { ScriptedTrustEngine.accept(it) }
        engine.handoffs.clear()
        engine.down = false
        risk.calls.clear()
        risk.failures.clear()
        risk.answer = { ScriptedRisk.verdict(it, 12, "LOW", "APPROVE") }
        risk.down = false
    }

    private val createBody =
        """{"merchant_id":"mer_001","terminal_id":"term_001_01","amount":"87.50","currency":"ILS",""" +
            """"order_reference":"ORD-1","channel":"pos_nfc_qr"}"""

    private fun create(body: String = createBody, tenant: String = "sbka", key: String = "create-" + System.nanoTime()) =
        mvc.post("/v1/payment-requests") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun json(r: ResultActionsDsl): JsonNode = mapper.readTree(r.andReturn().response.contentAsString)

    private fun newRequest(): JsonNode = json(create().andExpect { status { isCreated() } })

    private fun approve(id: String, tenant: String = "sbkc", key: String = "approve-" + System.nanoTime()) =
        mvc.post("/v1/payment-requests/$id/approval") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"approval_jws":"a.b.c","liveness_evidence":"e30"}"""
        }

    private fun events(type: String, aggregate: String) = jdbc
        .sql("SELECT count(*) FROM outbox WHERE event_type = :t AND aggregate_id = :a")
        .param("t", type)
        .param("a", aggregate)
        .query(Long::class.java)
        .single()

    @Test
    fun `a POS creates a request for 120 seconds with a signed link for NFC and QR and an event`() {
        val r = create().andExpect {
            status { isCreated() }
            header { string("Location", org.hamcrest.Matchers.startsWith("/v1/payment-requests/rq_")) }
            jsonPath("$.status") { value("CREATED") }
            jsonPath("$.merchant.name") { value("Sandbox Corner Grocery Ramallah") }
            jsonPath("$.created_at") { value("2026-12-09T17:41:55.123Z") }
            jsonPath("$.expires_at") { value("2026-12-09T17:43:55.123Z") }
        }
        val body = json(r)
        val id = body["id"].asText()
        assertEquals("pay_" + id.removePrefix("rq_"), body["payment_id"].asText())
        val url = body["link"]["url"].asText()
        assertTrue(url.startsWith("https://pay.facepal.example/r/$id?sig="), url)
        assertEquals(url, body["qr_payload"].asText())
        assertEquals(url, body["ndef_uri"].asText())

        // The app checks the link with FacePal's published key before any payment screen opens.
        val jwks = json(mvc.get("/.well-known/jwks.json").andExpect { status { isOk() } })
        assertFalse(jwks.toString().contains("\"d\""), "a private key part was published")
        val key = com.nimbusds.jose.jwk.JWKSet.parse(jwks.toString()).keys.single().toECKey()
        val link = StrictJws.parse(body["link"]["jws"].asText(), "facepal-link+jws")
        assertTrue(link.isSignedBy(key.toECPublicKey()))
        val claims = mapper.readTree(link.payload)
        assertEquals(id, claims["request_id"].asText())
        assertEquals("87.50", claims["amount"].asText())
        assertEquals("term_001_01", claims["terminal_id"].asText())
        assertEquals("sbka", claims["tenant_id"].asText())
        assertEquals(claims["iat"].asLong() + 120, claims["exp"].asLong())
        assertEquals(1, events("PAYMENT_CREATED", body["payment_id"].asText()))
    }

    @Test
    fun `each bank's app reads signed SDK settings from its tenant file`() {
        val res = mvc.get("/v1/sdk-settings/sbka").andExpect {
            status { isOk() }
            header { string("Cache-Control", "public, max-age=300") }
        }
        val jws = json(res)["settings_jws"].asText()
        val key = com.nimbusds.jose.jwk.JWKSet.parse(json(mvc.get("/.well-known/jwks.json")).toString()).keys.single().toECKey()
        val parsed = StrictJws.parse(jws, "facepal-settings+jws")
        assertTrue(parsed.isSignedBy(key.toECPublicKey()))
        val c = mapper.readTree(parsed.payload)
        assertEquals("sbka", c["tenant_id"].asText())
        assertEquals(c["iat"].asLong() + 24 * 3600, c["exp"].asLong())
        assertTrue(c["enabled"].asBoolean())
        assertEquals("bank_confirmation", c["fallback"].asText())
        assertEquals("0.90", c["face_check"]["min_match"].asText())
        assertTrue(c["face_check"]["min_match"].isTextual, "thresholds are decimal strings")
        assertTrue(c["device_policy"]["require_attestation"].asBoolean())
        // The same signature is served again within the hour: the HSM is not a public endpoint's to spend.
        assertEquals(jws, json(mvc.get("/v1/sdk-settings/sbka"))["settings_jws"].asText())
        mvc.get("/v1/sdk-settings/nosuchbank").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("TENANT_UNKNOWN") }
        }
    }

    @Test
    fun `IN-09 gateway-api reads the bank's SDK rollout for the dashboard, and only its own bank's`() {
        mvc.get("/internal/gateway/v1/sdk/settings") { header("X-FacePal-Tenant", "sbka") }.andExpect {
            status { isOk() }
            jsonPath("$.rollout_percent") { isNumber() }
            jsonPath("$.cohorts") { isArray() }
            jsonPath("$.kill_switch") { value(false) }
            jsonPath("$.fallback") { value("bank-confirmation") }
            jsonPath("$.face_check.min_match") { value("0.90") }
        }
        mvc.get("/internal/gateway/v1/sdk/settings") { header("X-FacePal-Tenant", "nosuchbank") }.andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("TENANT_UNKNOWN") }
        }
        mvc.get("/internal/gateway/v1/sdk/settings").andExpect { status { isBadRequest() } }
    }

    private fun putRollout(
        body: String,
        tenant: String = "sbkc",
        key: String = "rollout-" + System.nanoTime(),
        actor: String? = "u_eng_1",
        checker: String? = "u_frm_1",
    ) = mvc.put("/internal/gateway/v1/sdk/settings") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        actor?.let { header("X-FacePal-Actor-Sub", it) }
        checker?.let { header("X-FacePal-Checker-Sub", it) }
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private fun rolloutVersion(tenant: String = "sbkc") =
        json(mvc.get("/internal/gateway/v1/sdk/settings") { header("X-FacePal-Tenant", tenant) })["version"].asInt()

    private fun history(query: String = "", tenant: String = "sbkc") =
        mvc.get("/internal/gateway/v1/sdk/settings/history$query") { header("X-FacePal-Tenant", tenant) }

    @Test
    fun `IN-05 the rollout's history lists each change newest first with who made and approved it`() {
        val v = rolloutVersion()
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":5,"cohorts":["staff"],"kill_switch":false}""")
            .andExpect { status { isOk() } }
        putRollout(
            """{"version":${v + 1},"min_version":"1.0.0","rollout_percent":0,"cohorts":["staff","pilot"],"kill_switch":true}""",
            actor = "u_eng_2",
            checker = "u_frm_2",
        ).andExpect { status { isOk() } }
        val page = json(history("?limit=2").andExpect { status { isOk() } })
        val items = page["items"]
        assertEquals(2, items.size())
        assertEquals(v + 2, items[0]["version"].asInt())
        assertEquals(0, items[0]["rollout_percent"].asInt())
        assertEquals(listOf("staff", "pilot"), items[0]["cohorts"].map { it.asText() })
        assertTrue(items[0]["kill_switch"].asBoolean())
        assertEquals("u_eng_2", items[0]["changed_by"].asText())
        assertEquals("u_frm_2", items[0]["approved_by"].asText())
        assertTrue(items[0].has("changed_at"))
        assertEquals(v + 1, items[1]["version"].asInt())
        assertEquals(5, items[1]["rollout_percent"].asInt())
        assertEquals((v + 1).toString(), page["next_cursor"].asText())
    }

    @Test
    fun `IN-05 paging the history ends with version 0, the tenant file's values, with nobody named`() {
        val v = rolloutVersion()
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":3,"cohorts":[],"kill_switch":false}""")
            .andExpect { status { isOk() } }
        val seen = mutableListOf<Int>()
        var cursor: String? = null
        var last: com.fasterxml.jackson.databind.JsonNode
        do {
            last = json(history("?limit=3" + (cursor?.let { "&cursor=$it" } ?: "")).andExpect { status { isOk() } })
            last["items"].forEach { seen += it["version"].asInt() }
            cursor = last["next_cursor"].takeUnless { it == null || it.isNull }?.asText()
        } while (cursor != null)
        assertEquals((v + 1 downTo 0).toList(), seen, "every version once, newest first")
        val base = last["items"].last()
        assertEquals(0, base["version"].asInt())
        assertEquals(emptyList<String>(), listOf("changed_at", "changed_by", "approved_by").filter { base.has(it) })
        val file = org.yaml.snakeyaml.Yaml().load<Map<String, Any?>>(
            File(System.getProperty("facepal.root") ?: "../..", "tenants/sbkc.yaml").readText(),
        )["sdk"] as Map<*, *>
        assertEquals(file["rollout_percent"], base["rollout_percent"].asInt())
        assertEquals(file["cohorts"] ?: emptyList<String>(), base["cohorts"].map { it.asText() })
    }

    @Test
    fun `IN-05 a history page outside its limits is refused, and an unknown bank has none`() {
        for (q in listOf("?limit=0", "?limit=101", "?limit=x", "?cursor=0", "?cursor=abc", "?cursor=-2")) {
            history(q).andExpect { status { isBadRequest() } }
        }
        history(tenant = "nosuchbank").andExpect { status { isNotFound() } }
    }

    @Test
    fun `IN-04 an engineer's rollout change approved by a fraud manager reaches the signed settings, and a repeat answers the same`() {
        val v = rolloutVersion()
        val body = """{"version":$v,"min_version":"1.0.0","rollout_percent":10,"cohorts":["staff"],"kill_switch":false}"""
        val key = "rollout-once-" + System.nanoTime()
        val first = json(putRollout(body, key = key).andExpect { status { isOk() } })
        assertEquals(v + 1, first["version"].asInt())
        assertEquals(10, first["rollout_percent"].asInt())
        assertEquals("staff", first["cohorts"][0].asText())
        assertTrue(first["changed_at"].isTextual)
        assertEquals(first, json(putRollout(body, key = key).andExpect { status { isOk() } }))
        assertEquals(v + 1, rolloutVersion())
        val jws = json(mvc.get("/v1/sdk-settings/sbkc"))["settings_jws"].asText()
        assertEquals(10, mapper.readTree(StrictJws.parse(jws, "facepal-settings+jws").payload)["rollout_percent"].asInt())
    }

    @Test
    fun `IN-04 a change made from an older version is refused, so an approval cannot undo a newer change`() {
        val v = rolloutVersion()
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":1}""").andExpect { status { isOk() } }
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":50}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("VERSION_CHANGED") }
        }
    }

    @Test
    fun `IN-04 a rollout change needs a maker and a different checker, and changes nothing else`() {
        val v = rolloutVersion()
        val ok = """{"version":$v,"min_version":"1.0.0","rollout_percent":1}"""
        putRollout(ok, checker = null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CHECKER_REQUIRED") }
        }
        putRollout(ok, checker = "u_eng_1").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MAKER_CANNOT_APPROVE") }
        }
        putRollout(ok, actor = null).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("ACTOR_REQUIRED") }
        }
        putRollout("""{"version":$v,"min_version":"9.9.9","rollout_percent":1}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("SETTING_NOT_CHANGEABLE") }
        }
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":1,"face_check":{"min_match":"0.50"}}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("SETTING_NOT_CHANGEABLE") }
        }
        for (bad in listOf(
            """{"version":$v,"min_version":"1.0.0","rollout_percent":101}""",
            """{"version":$v,"min_version":"1.0.0","rollout_percent":1,"cohorts":["Staff Members"]}""",
            """{"version":$v,"min_version":"1.0.0","rollout_percent":1,"cohorts":["staff","staff"]}""",
            """{"min_version":"1.0.0","rollout_percent":1}""",
            """{"version":$v,"min_version":"1.0.0","rollout_percent":1,"thresholds":{"match_min":0.5}}""",
        )) {
            putRollout(bad).andExpect { status { isBadRequest() } }
        }
        putRollout("""{"version":$v,"min_version":"1.0.0","rollout_percent":1}""", tenant = "nosuchbank").andExpect {
            status { isNotFound() }
        }
        assertEquals(v, rolloutVersion())
    }

    @Test
    fun `a repeated create returns the first request, a different body with the same key is a conflict`() {
        val first = json(create(key = "pos-04-0001"))
        val again = json(create(key = "pos-04-0001").andExpect { status { isCreated() } })
        assertEquals(first, again)
        create(body = createBody.replace("87.50", "88.00"), key = "pos-04-0001").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("IDEMPOTENCY_CONFLICT") }
        }
    }

    @Test
    fun `requests that break the contract or the merchant's set-up are refused`() {
        create(tenant = "sbkb").andExpect { jsonPath("$.code") { value("MERCHANT_NOT_IN_TENANT") } }
        create(body = createBody.replace("term_001_01", "term_002_01")).andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("TERMINAL_UNKNOWN") }
        }
        create(body = createBody.replace("mer_001", "mer_999")).andExpect { jsonPath("$.code") { value("MERCHANT_UNKNOWN") } }
        for (bad in listOf(
            "\"87.50\"" to "87.5",
            "\"87.50\"" to "\"87.5\"",
            "\"ILS\"" to "\"ils\"",
            "\"87.50\"" to "\"0.00\"",
            "\"pos_nfc_qr\"" to "\"fax\"",
        )) {
            create(body = createBody.replace(bad.first, bad.second)).andExpect { status { is4xxClientError() } }
        }
        create(body = createBody.replace("}", ""","face_image":"x"}""")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        mvc
            .post("/v1/payment-requests") {
                header("X-FacePal-Tenant", "sbka")
                contentType = MediaType.APPLICATION_JSON
                content = createBody
            }.andExpect { jsonPath("$.code") { value("IDEMPOTENCY_KEY_REQUIRED") } }
    }

    @Test
    fun `the customer's phone, at another bank, reads what it will sign, until the request expires`() {
        val id = newRequest()["id"].asText()
        mvc.get("/v1/payment-requests/$id") { header("X-FacePal-Tenant", "sbkc") }.andExpect {
            status { isOk() }
            jsonPath("$.tenant_id") { value("sbka") }
            jsonPath("$.amount") { value("87.50") }
            jsonPath("$.nonce") { value(org.hamcrest.Matchers.matchesPattern("^[A-Za-z0-9_-]{22}$")) }
            jsonPath("$.issued_at") { value("2026-12-09T17:41:55.123Z") }
            jsonPath("$.link") { doesNotExist() }
        }
        mvc.get("/v1/payment-requests/rq_01JF8Q2K9D4X7M5N3P2R6S8T0A").andExpect { status { isNotFound() } }
        mvc.get("/v1/payment-requests/not-an-id").andExpect { status { isNotFound() } }
        clock.now = clock.now.plus(Duration.ofSeconds(121))
        mvc.get("/v1/payment-requests/$id").andExpect {
            status { isGone() }
            jsonPath("$.code") { value("EXPIRED") }
        }
    }

    @Test
    fun `an accepted approval authorises the payment once and a repeat gets the same answer`() {
        val req = newRequest()
        val id = req["id"].asText()
        val payment = req["payment_id"].asText()
        // Other tests approve with the same device: count this test's events only.
        val checksBefore = events("FACE_CHECK_COMPLETED", "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B")
        approve(id, key = "phone-1").andExpect {
            status { isAccepted() }
            jsonPath("$.id") { value(payment) }
            jsonPath("$.status") { value("AUTHORISED") }
            jsonPath("$.pos_result") { value("PENDING") }
        }
        val asked = trust.calls.single()
        assertEquals("sbkc", asked.payerTenantId)
        assertEquals("87.50", asked.request.amount)
        assertEquals("term_001_01", asked.request.terminalId)
        assertEquals(Instant.parse("2026-12-09T17:41:55.123Z"), asked.request.issuedAt)

        val h = engine.handoffs.single()
        assertEquals(payment, h.paymentId)
        assertEquals(id, h.requestId)
        assertEquals("sbkc", h.payerTenantId)
        assertEquals("sbka", h.merchantTenantId)
        assertEquals("87.50", h.amount)
        assertEquals("acct_tok_A1", h.sourceAccountRef)
        assertEquals("ORD-1", h.orderReference)
        assertEquals("pos_nfc_qr", h.channel, "RP-07: the channel goes with the payment (ADR-0050)")
        assertEquals(asked.approvalJws, h.approval!!.approvalJws, "TX-06: the signed approval goes with the payment (ADR-0076)")
        assertEquals("passed", h.approval!!.attestation)
        assertTrue(asked.approvalJws !in h.toString(), "a logged hand-over never shows the approval")

        approve(id, key = "phone-1").andExpect { status { isAccepted() } }
        assertEquals(1, trust.calls.size, "a repeat must not be verified again")
        assertEquals(1, engine.handoffs.size, "a repeat must not be handed over again")
        approve(id, key = "phone-2").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REQUEST_NOT_PENDING") }
        }
        assertEquals(1, events("APPROVAL_SIGNED", payment))
        assertEquals(checksBefore + 1, events("FACE_CHECK_COMPLETED", "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B"))
        val payloads = jdbc.sql("SELECT payload FROM outbox").query(String::class.java).list().joinToString()
        assertFalse(payloads.contains("acct_tok"), "an account reference reached an event")
        assertFalse(payloads.contains(asked.request.nonce), "the nonce reached an event")
    }

    @Test
    fun `a refused approval answers with its code and leaves the request open`() {
        val req = newRequest()
        val id = req["id"].asText()
        trust.answer = { VerificationResult("REFUSED", code = "FIELD_MISMATCH:amount") }
        approve(id).andExpect {
            status { isForbidden() }
            content { contentType("application/problem+json") }
            jsonPath("$.code") { value("FIELD_MISMATCH:amount") }
        }
        assertEquals(1, events("APPROVAL_REFUSED", req["payment_id"].asText()))
        trust.answer = { ScriptedTrustEngine.accept(it) }
        approve(id).andExpect { status { isAccepted() } }
    }

    @Test
    fun `refusal codes map to the contract's statuses`() {
        val expected = mapOf(
            "APPROVAL_MALFORMED" to 400,
            "SIGNATURE_INVALID" to 403,
            "DEVICE_REVOKED" to 403,
            "FACEPAL_BLOCKED" to 403,
            "REENROLMENT_REQUIRED" to 403,
            "EVIDENCE_LIVENESS_LOW" to 403,
            "REPLAY" to 409,
        )
        for ((code, status) in expected) {
            val id = newRequest()["id"].asText()
            trust.answer = { VerificationResult("REFUSED", code = code) }
            approve(id).andExpect {
                status { isEqualTo(status) }
                jsonPath("$.code") { value(code) }
            }
        }
    }

    @Test
    fun `an approval after 120 seconds is gone and the request expires`() {
        val req = newRequest()
        val id = req["id"].asText()
        clock.now = clock.now.plusSeconds(125)
        trust.answer = { VerificationResult("REFUSED", code = "EXPIRED") }
        approve(id).andExpect {
            status { isGone() }
            jsonPath("$.code") { value("EXPIRED") }
        }
        assertEquals(1, events("PAYMENT_EXPIRED", req["payment_id"].asText()))
    }

    @Test
    fun `if the trust engine cannot answer, nothing is remembered and the phone can retry`() {
        val id = newRequest()["id"].asText()
        trust.answer = { error("connection refused") }
        approve(id, key = "phone-retry").andExpect {
            status { isInternalServerError() }
            jsonPath("$.code") { value("INTERNAL") }
        }
        trust.answer = { ScriptedTrustEngine.accept(it) }
        approve(id, key = "phone-retry").andExpect { status { isAccepted() } }
    }

    @Test
    fun `if the engine cannot take the payment, the approval is not recorded and can be sent again`() {
        val req = newRequest()
        val id = req["id"].asText()
        engine.down = true
        approve(id, key = "phone-a").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("ENGINE_UNAVAILABLE") }
        }
        assertEquals(0, events("APPROVAL_SIGNED", req["payment_id"].asText()))
        mvc.get("/v1/payment-requests/$id").andExpect { jsonPath("$.status") { value("CREATED") } }
        engine.down = false
        approve(id, key = "phone-a").andExpect { status { isAccepted() } }
        assertEquals(1, engine.handoffs.size)
    }

    @Test
    fun `only the merchant's bank cancels, and an approval after a cancellation is refused`() {
        val req = newRequest()
        val id = req["id"].asText()
        fun cancel(tenant: String) = mvc.post("/v1/payment-requests/$id/cancellations") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", "cancel-$tenant")
            contentType = MediaType.APPLICATION_JSON
            content = """{"reason":"customer left"}"""
        }
        cancel("sbkc").andExpect { status { isNotFound() } }
        cancel("sbka").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("CANCELLED") }
            jsonPath("$.pos_result") { value("CANCELLED") }
            jsonPath("$.customer_message") { value("The shop cancelled this payment. No money was taken.") }
        }
        assertEquals(1, events("PAYMENT_CANCELLED", req["payment_id"].asText()))
        approve(id).andExpect { jsonPath("$.code") { value("REQUEST_NOT_PENDING") } }
        assertEquals("CANCELLED", trust.calls.single().request.status)
    }

    // ---- Stage S: the risk engine decides after the trust engine (ADR-0024) -----------------

    private fun payerView(id: String): JsonNode = json(mvc.get("/v1/payment-requests/$id").andExpect { status { isOk() } })

    @Test
    fun `CU-04 the customer's own limits from the trust engine reach the risk engine as they are`() {
        val limits = CustomerLimits("300.00", "900.00", "ILS")
        trust.answer = { ScriptedTrustEngine.accept(it).copy(customerLimits = limits) }
        approve(newRequest()["id"].asText()).andExpect { status { isAccepted() } }
        assertEquals(limits, risk.calls.single().customerLimits)
        // FD-07 (ADR-0079): the account goes to the risk engine as a fingerprint, never as its reference.
        assertTrue(AccountFingerprint.isOne(risk.calls.single().accountFingerprint!!))
        assertFalse(risk.calls.single().toString().contains("acct_tok_A1"))
    }

    @Test
    fun `a low score approves, the risk engine sees scores and never faces, and the engine gets the verdict`() {
        val req = newRequest()
        approve(req["id"].asText()).andExpect { status { isAccepted() } }
        val asked = risk.calls.single()
        assertEquals(req["payment_id"].asText(), asked.paymentId)
        assertEquals("sbkc", asked.tenantId, "the payer's bank, whose bands and limits apply")
        assertEquals("mer_001", asked.merchantId)
        assertEquals("87.50", asked.amount)
        assertEquals("pos_nfc_qr", asked.channel)
        assertEquals("fp_01JF8Q2K9D4X7M5N3P2R6S8T0C", asked.fpid)
        assertEquals("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B", asked.deviceId)
        assertFalse(asked.stepUp)
        assertEquals(BigDecimal("0.97"), asked.faceCheck.matchScore)
        assertEquals(BigDecimal("0.02"), asked.faceCheck.deepfakeScore)
        // ADR-0040: the whole record the trust engine read, for the risk engine to keep (FC-01).
        assertEquals(BigDecimal("0.99"), asked.faceCheck.livenessScore)
        assertEquals("Pixel 9", asked.faceCheck.deviceModel)
        assertEquals(400L, asked.faceCheck.durationsMs!!["capture"])
        // IN-09 (ADR-0062): the rollout version the phone held, so the dashboard can count phones per version.
        assertEquals(3, asked.faceCheck.settingsVersion)
        val event = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FACE_CHECK_COMPLETED' AND payload LIKE :p")
            .param("p", "%" + req["payment_id"].asText() + "%").query(String::class.java).single()
        assertEquals(3, ObjectMapper().readTree(event)["settings_version"].asInt(), "facepal.face_check.v1 carries it too")
        val verdict = engine.handoffs.single().risk!!
        assertEquals("APPROVE", verdict.action)
        assertEquals(12, verdict.score)
        assertEquals("lgbm-test", verdict.modelVersion)
    }

    @Test
    fun `a medium score asks for a second look with a new nonce, and the step-up approves`() {
        val req = newRequest()
        val id = req["id"].asText()
        val firstNonce = payerView(id)["nonce"].asText()
        risk.answer =
            { if (it.stepUp) ScriptedRisk.verdict(it, 52, "MEDIUM", "APPROVE") else ScriptedRisk.verdict(it, 52, "MEDIUM", "STEP_UP") }
        approve(id, key = "look-1").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("STEP_UP_REQUIRED") }
        }
        approve(id, key = "look-1").andExpect { status { isForbidden() } } // a repeat: the same answer
        assertEquals(1, risk.calls.size)
        assertTrue(engine.handoffs.isEmpty())
        val view = payerView(id)
        assertEquals("CREATED", view["status"].asText())
        assertTrue(view["step_up_required"].asBoolean())
        assertTrue(view["nonce"].asText() != firstNonce, "the trust engine claimed the first nonce: the second look signs a new one")
        assertEquals(22, view["nonce"].asText().length)

        trust.answer = { r -> ScriptedTrustEngine.accept(r).copy(stepUp = r.request.stepUpRequired) }
        approve(id, key = "look-2").andExpect { status { isAccepted() } }
        assertTrue(trust.calls.last().request.stepUpRequired, "the trust engine checks the phone signed step_up")
        assertTrue(risk.calls.last().stepUp)
        assertTrue(engine.handoffs.single().stepUpConfirmed)
        assertEquals(1, events("APPROVAL_REFUSED", req["payment_id"].asText()))
    }

    @Test
    fun `a high score hands the payment over to be held for the bank's analyst`() {
        val req = newRequest()
        val until = clock.now.plus(Duration.ofMinutes(10))
        risk.answer = { ScriptedRisk.verdict(it, 76, "HIGH", "HOLD", holdUntil = until) }
        approve(req["id"].asText()).andExpect {
            status { isAccepted() }
            jsonPath("$.status") { value("HELD") }
            jsonPath("$.pos_result") { value("PENDING") }
        }
        val verdict = engine.handoffs.single().risk!!
        assertEquals("HOLD", verdict.action)
        assertEquals(until, verdict.holdUntil)
        assertEquals(1, events("APPROVAL_SIGNED", req["payment_id"].asText()))
    }

    @Test
    fun `a critical score, a limit or a blocked device declines before any money moves`() {
        for (code in listOf("RISK_CRITICAL", "LIMIT_EXCEEDED", "DEVICE_BLOCKED")) {
            engine.handoffs.clear()
            val req = newRequest()
            val id = req["id"].asText()
            risk.answer = { ScriptedRisk.verdict(it, 95, "CRITICAL", "DECLINE", decline = code) }
            approve(id).andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value(code) }
                jsonPath("$.detail") { value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("score"))) }
            }
            assertEquals("DECLINED", payerView(id)["status"].asText())
            // The engine records the decline, so the POS and the merchant see it; the bank is never asked.
            val verdict = engine.handoffs.single().risk!!
            assertEquals("DECLINE", verdict.action)
            assertEquals(code, verdict.declineCode)
            assertEquals(1, events("APPROVAL_REFUSED", req["payment_id"].asText()))
            assertEquals(0, events("APPROVAL_SIGNED", req["payment_id"].asText()))
            approve(id).andExpect { jsonPath("$.code") { value("REQUEST_NOT_PENDING") } }
        }
    }

    @Test
    fun `failed face checks are reported with the device the signature proved`() {
        val req = newRequest()
        val id = req["id"].asText()
        val weak =
            FaceCheckSummary(BigDecimal("0.41"), BigDecimal("0.99"), BigDecimal("0.81"), BigDecimal("0.02"), "facereader-2026.11", "1.0.0")
        trust.answer = {
            VerificationResult("REFUSED", code = "EVIDENCE_MATCH_LOW", deviceId = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B", faceCheck = weak)
        }
        approve(id, key = "weak-1").andExpect { jsonPath("$.code") { value("EVIDENCE_MATCH_LOW") } }
        approve(id, key = "weak-1").andExpect { status { isForbidden() } } // a repeat is not counted twice
        val f = risk.failures.single()
        assertEquals("sbkc", f.tenantId)
        assertEquals("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B", f.deviceId)
        assertEquals(req["payment_id"].asText(), f.paymentId)
        assertEquals("EVIDENCE_MATCH_LOW", f.code)
        // FC-02: the failed check's scores go with it (ADR-0040).
        assertEquals(BigDecimal("0.41"), f.faceCheck!!.matchScore)

        trust.answer = { VerificationResult("REFUSED", code = "SIGNATURE_INVALID") }
        approve(id).andExpect { status { isForbidden() } }
        assertEquals(1, risk.failures.size, "no device is proven without a signature")

        risk.down = true
        trust.answer = { VerificationResult("REFUSED", code = "EVIDENCE_RPPG_LOW", deviceId = "dev_01JF8Q2K9D4X7M5N3P2R6S8T0B") }
        approve(id).andExpect { jsonPath("$.code") { value("EVIDENCE_RPPG_LOW") } } // the phone still gets its answer
    }

    @Test
    fun `if the risk engine cannot answer, nothing is remembered and the phone can retry`() {
        val req = newRequest()
        val id = req["id"].asText()
        risk.down = true
        approve(id, key = "phone-r").andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("RISK_UNAVAILABLE") }
        }
        assertTrue(engine.handoffs.isEmpty(), "never paid without a risk decision")
        assertEquals(0, events("APPROVAL_SIGNED", req["payment_id"].asText()))
        risk.down = false
        approve(id, key = "phone-r").andExpect { status { isAccepted() } }
    }
}
