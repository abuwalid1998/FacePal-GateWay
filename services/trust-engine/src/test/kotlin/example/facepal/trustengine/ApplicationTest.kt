package example.facepal.trustengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.trustengine.approval.DeviceDirectory
import example.facepal.trustengine.approval.World
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Clock

/** The HTTP API with the real Redis replay store and the real tenant files. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
@AutoConfigureObservability(tracing = false)
class ApplicationTest(@Autowired val mvc: MockMvc) {
    companion object {
        val world = World()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("trust.tenants-dir") { File(System.getProperty("facepal.root") ?: "../..", "tenants").path }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun devices(): DeviceDirectory = DeviceDirectory { world.devices[it] }

        @Bean
        @Primary
        fun testClock(): Clock = world.clock
    }

    private val mapper = ObjectMapper()

    private fun body(jws: String, evidence: String, status: String = "CREATED"): String {
        val r = world.request
        return mapper.writeValueAsString(
            mapOf(
                "payer_tenant_id" to "sbka",
                "request" to
                    mapOf(
                        "id" to r.id,
                        "tenant_id" to r.tenantId,
                        "status" to status,
                        "amount" to r.amount,
                        "currency" to r.currency,
                        "merchant_id" to r.merchantId,
                        "merchant_name" to r.merchantName,
                        "terminal_id" to r.terminalId,
                        "nonce" to r.nonce,
                        "issued_at" to r.issuedAt.toString(),
                    ),
                "approval_jws" to jws,
                "liveness_evidence" to evidence,
            ),
        )
    }

    private fun verify(content: String, key: String = "k-" + content.hashCode()) = mvc.post("/internal/v1/approval-verifications") {
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        this.content = content
    }

    @Test
    fun `accepts once, accepts the same approval again, refuses a second approval of the request`() {
        val evidence = world.encode(world.evidenceRecord())
        val jws = world.sign(world.challenge(evidence))
        verify(body(jws, evidence)).andExpect {
            status { isOk() }
            jsonPath("$.result") { value("ACCEPTED") }
            jsonPath("$.device_id") { value(world.device.deviceId) }
            jsonPath("$.face_check.match") { value(0.97) }
            // ADR-0040: the whole record but its check ID, for the risk engine to keep.
            jsonPath("$.face_check.rppg_pulse") { value(true) }
            jsonPath("$.face_check.camera_integrity") { value("real") }
            jsonPath("$.face_check.attestation") { value("passed") }
            jsonPath("$.face_check.rooted") { value(false) }
            jsonPath("$.face_check.durations_ms.capture") { value(400) }
            jsonPath("$.face_check.durations_ms.geometry") { doesNotExist() }
        }
        verify(body(jws, evidence), key = "retry").andExpect { jsonPath("$.result") { value("ACCEPTED") } }
        world.clock.advance(java.time.Duration.ofSeconds(2))
        val again = world.sign(world.challenge(evidence))
        verify(body(again, evidence)).andExpect {
            jsonPath("$.result") { value("REFUSED") }
            jsonPath("$.code") { value("REPLAY") }
        }
    }

    @Test
    fun `refusals are answers with a code`() {
        val evidence = world.encode(world.evidenceRecord())
        val jws = world.sign(world.challenge(evidence).also { it["amount"] = "1.00" })
        verify(body(jws, evidence)).andExpect {
            status { isOk() }
            jsonPath("$.code") { value("FIELD_MISMATCH:amount") }
            jsonPath("$.device_id") { doesNotExist() }
        }
        verify(body(jws, evidence, status = "CANCELLED")).andExpect { jsonPath("$.code") { value("REQUEST_NOT_PENDING") } }
    }

    @Test
    fun `a verification without an Idempotency-Key or with a broken body is a client error`() {
        mvc
            .post("/internal/v1/approval-verifications") {
                contentType = MediaType.APPLICATION_JSON
                content = body("a.b.c", "e30")
            }.andExpect { status { isBadRequest() } }
        verify("""{"payer_tenant_id":"sbka"}""").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    @Test
    fun `TX-06 the evidence answer never carries the nonce or the account reference`() {
        val r = world.request
        val evidence = world.encode(world.evidenceRecord())
        val answer =
            mvc.post("/internal/v1/approval-evidence") {
                header("Idempotency-Key", "kept-1")
                contentType = MediaType.APPLICATION_JSON
                content =
                    mapper.writeValueAsString(
                        mapOf(
                            "approval_jws" to world.sign(world.challenge(evidence)),
                            "payer_tenant_id" to "sbka",
                            "request_id" to r.id,
                            "merchant_tenant_id" to r.tenantId,
                            "amount" to r.amount,
                            "currency" to r.currency,
                            "merchant_id" to r.merchantId,
                            "terminal_id" to r.terminalId,
                        ),
                    )
            }.andExpect {
                status { isOk() }
                jsonPath("$.signature_valid") { value(true) }
                jsonPath("$.key_id") { value("key-dev-1") }
                jsonPath("$.liveness_evidence_sha256") { value(world.sha256(evidence)) }
                jsonPath("$.challenge.signed_at") { exists() }
            }.andReturn().response.contentAsString
        assert(r.nonce !in answer && "acct_tok" !in answer) { answer }
    }

    @Test
    fun `an enrolment face scan is judged by the same rules`() {
        fun check(evidence: String) = mvc.post("/internal/v1/evidence-checks") {
            header("Idempotency-Key", "ev-" + evidence.hashCode())
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("tenant_id" to "sbkc", "liveness_evidence" to evidence))
        }
        check(world.encode(world.evidenceRecord())).andExpect {
            jsonPath("$.result") { value("ACCEPTED") }
            jsonPath("$.face_check.model_version") { value("facereader-2026.11") }
        }
        // IN-09 (ADR-0062): the rollout version the phone holds comes back for the risk engine to keep.
        check(world.encode(world.evidenceRecord().also { it["settings_version"] = 4 })).andExpect {
            jsonPath("$.face_check.settings_version") { value(4) }
        }
        // Sandbox Bank C asks for a match of 0.92 (tenants/sbkc.yaml).
        val weak = world.evidenceRecord()

        @Suppress("UNCHECKED_CAST")
        val scores = weak["scores"] as MutableMap<String, Any?>
        scores["match"] = 0.91
        check(world.encode(weak)).andExpect { jsonPath("$.code") { value("EVIDENCE_MATCH_LOW") } }
        // In an approval, a failed check names the device the signature proved (the risk engine counts it, FF-08).
        scores["match"] = 0.5
        val failed = world.encode(weak)
        // A fresh request: the shared one's nonce went to an earlier test's approval.
        val nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.SecureRandom().generateSeed(16))
        world.request = world.request.copy(nonce = nonce)
        verify(body(world.sign(world.challenge(failed)), failed)).andExpect {
            jsonPath("$.result") { value("REFUSED") }
            jsonPath("$.code") { value("EVIDENCE_MATCH_LOW") }
            jsonPath("$.device_id") { value(world.device.deviceId) }
            // FC-02: the failed check's scores travel with it, so the dashboard shows why (ADR-0040).
            jsonPath("$.face_check.match") { value(0.5) }
            jsonPath("$.face_check.device_model") { value("Pixel 9") }
        }
    }

    @Test
    fun `health, readiness with Redis, and metrics`() {
        mvc.get("/actuator/health/readiness").andExpect { status { isOk() } }
        verify(body("a.b.c", "e30"), key = "metrics").andExpect { jsonPath("$.code") { value("APPROVAL_MALFORMED") } }
        mvc.get("/actuator/prometheus").andExpect {
            status { isOk() }
            val metric = "facepal_trust_verifications_total{application=\"trust-engine\",code=\"APPROVAL_MALFORMED\""
            content { string(org.hamcrest.Matchers.containsString(metric)) }
        }
    }
}
