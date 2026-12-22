package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

/** risk-v1 end to end: PostgreSQL, Redis, the real tenant files and fake live and shadow models. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
class ApplicationTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient, @Autowired val redis: StringRedisTemplate) {
    companion object {
        val live = FakeModelServer()
        val shadow = FakeModelServer(version = "lgbm-shadow", probability = 0.5)

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
            r.add("risk.shadow-model-url") { shadow.url }
            // The 40 ms budget is ModelClientTest's subject; here a busy machine must not degrade the score.
            r.add("risk.model-timeout") { "2s" }
        }

        @JvmStatic
        @AfterAll
        fun stop() {
            live.close()
            shadow.close()
        }
    }

    private val mapper = ObjectMapper()

    @BeforeEach
    fun reset() {
        live.probability = 0.05
        live.status = 200
    }

    private fun payment() = "pay_" + Ids.ulid()

    private fun device() = "dev_t" + UUID.randomUUID().toString().replace("-", "").take(20)

    private fun request(
        paymentId: String = payment(),
        device: String = device(),
        fpid: String = "fp_t" + UUID.randomUUID().toString().replace("-", "").take(20),
        amount: String = "40.00",
        stepUp: Boolean = false,
        tenant: String = "sbka",
    ) = """{"payment_id":"$paymentId","tenant_id":"$tenant","merchant_id":"M-12345","amount":"$amount","currency":"ILS",
        "channel":"pos_nfc_qr","fpid":"$fpid","device_id":"$device","step_up":$stepUp,
        "face_check":$faceCheck}"""

    // risk-v1 FaceCheckContext as the payment request service sends it (ADR-0040).
    private val faceCheck = """{"match_score":0.96,"deepfake_score":0.01,"liveness_score":0.98,"rppg_score":0.8,
        "rppg_pulse":true,"camera_integrity":"real","attestation":"passed","rooted":false,"model_version":"facereader-2026.11",
        "sdk_version":"1.0.0","device_model":"Pixel 9","os_version":"15","durations_ms":{"capture":400,"match":120}}"""

    private fun assess(body: String, key: String = UUID.randomUUID().toString(), status: Int = 201): JsonNode {
        val res = mvc.post("/internal/v1/risk/assessments") {
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString
        return mapper.readTree(res)
    }

    private fun events(paymentId: String, type: String? = null): List<JsonNode> = jdbc
        .sql("SELECT event_type, payload FROM outbox WHERE aggregate_id = :id ORDER BY created_at")
        .param("id", paymentId)
        .query { rs, _ -> rs.getString(1) to mapper.readTree(rs.getString(2)) }
        .list().filter { type == null || it.first == type }.map { it.second }

    @Test
    fun `low risk is approved, logged with its features, and a repeat returns the first answer`() {
        val pay = payment()
        val body = request(paymentId = pay)
        val first = assess(body, key = "k-$pay")
        assertEquals(
            listOf("5", "LOW", "APPROVE", "lgbm-fake"),
            listOf(first["score"], first["band"], first["action"], first["model_version"]).map {
                it.asText()
            },
        )
        assertTrue(first["rules_version"].asText().startsWith("rules/1+sbka."))
        assertEquals(first, assess(body, key = "k-$pay"))
        assertEquals(1, events(pay, "RISK_SCORED").size)
        val log = events(pay, "DECISION_LOGGED").single()
        assertEquals(15, log["features"].size())
        assertEquals("risk-features/1", log["feature_set"].asText())
        assertEquals(first, mapper.readTree(mvc.get("/internal/v1/risk/assessments/$pay").andReturn().response.contentAsString))
        // The same key with another body is refused.
        mvc.post("/internal/v1/risk/assessments") {
            header("Idempotency-Key", "k-$pay")
            contentType = MediaType.APPLICATION_JSON
            content = body.replace("40.00", "41.00")
        }.andExpect { status { isConflict() } }
    }

    @Test
    fun `medium asks for a step-up and the step-up approval goes through, counted once`() {
        live.probability = 0.5
        val pay = payment()
        val fpid = "fp_stepup" + UUID.randomUUID().toString().take(8).replace("-", "")
        val dev = device()
        assertEquals("STEP_UP", assess(request(paymentId = pay, fpid = fpid, device = dev))["action"].asText())
        assertEquals(0L, redis.opsForZSet().zCard("facepal:risk:fpid:$fpid:pay"))
        assertEquals("APPROVE", assess(request(paymentId = pay, fpid = fpid, device = dev, stepUp = true))["action"].asText())
        assertEquals(1L, redis.opsForZSet().zCard("facepal:risk:fpid:$fpid:pay"))
    }

    @Test
    fun `high is held with an alert`() {
        live.probability = 0.8
        val pay = payment()
        val a = assess(request(paymentId = pay))
        assertEquals("HOLD", a["action"].asText())
        assertTrue(a.has("hold_until"))
        assertEquals("P2", events(pay, "FRAUD_ALERT_RAISED").single()["priority"].asText())
    }

    @Test
    fun `critical declines, blocks the device for a day, and the block holds`() {
        live.probability = 0.95
        val dev = device()
        val pay = payment()
        val a = assess(request(paymentId = pay, device = dev))
        assertEquals(listOf("DECLINE", "RISK_CRITICAL"), listOf(a["action"].asText(), a["decline_code"].asText()))
        assertTrue(a.has("device_blocked_until"))
        assertEquals("P1", events(pay, "FRAUD_ALERT_RAISED").single()["priority"].asText())
        live.probability = 0.01
        val next = assess(request(device = dev))
        assertEquals(listOf("DECLINE", "DEVICE_BLOCKED"), listOf(next["action"].asText(), next["decline_code"].asText()))
    }

    @Test
    fun `without the model the decision is rules only and at least Medium`() {
        live.status = 503
        val a = assess(request())
        assertEquals(
            listOf("rules-only", "MEDIUM", "STEP_UP"),
            listOf(a["model_version"].asText(), a["band"].asText(), a["action"].asText()),
        )
        assertEquals("MODEL_UNAVAILABLE", a["reasons"][0]["code"].asText())
    }

    @Test
    fun `limits from the bank's file decline`() {
        val a = assess(request(amount = "3000.01", tenant = "sbkb"))
        assertEquals("LIMIT_EXCEEDED", a["decline_code"].asText())
        // Within Bank A's limits: not declined, but a first-seen device paying this much is held.
        assertEquals("HOLD", assess(request(amount = "3000.01", tenant = "sbka"))["action"].asText())
    }

    @Test
    fun `RP-28 an assessment keeps the limits it applied, the lower of the customer's and the bank's, and the day's total`() {
        val fpid = "fp_t" + UUID.randomUUID().toString().replace("-", "").take(20)
        val dev = device()
        val first = payment()
        val firstAction = assess(
            request(paymentId = first, device = dev, fpid = fpid, amount = "100.00", tenant = "sbkb"),
        )["action"].asText()
        val second = payment()
        val limits = ""","customer_limits":{"per_payment":"2000.00","per_day":"7000.00","currency":"ILS"}"""
        assess(
            request(paymentId = second, device = dev, fpid = fpid, amount = "250.00", tenant = "sbkb").replace(
                ",\"step_up\":false",
                limits + ",\"step_up\":false",
            ),
        )
        val row = jdbc
            .sql("SELECT limit_per_payment, limit_daily, daily_total FROM risk_assessments WHERE payment_id = :p")
            .param("p", second)
            .query { rs, _ ->
                listOf(rs.getBigDecimal(1).toPlainString(), rs.getBigDecimal(2).toPlainString(), rs.getBigDecimal(3).toPlainString())
            }
            .single()
        // Bank B allows 3000.00 a payment and 6000.00 a day; the customer 2000.00 and 7000.00.
        // A step-up is not a payment yet, so only an answered first payment counts toward the day.
        val total = if (firstAction == "STEP_UP") "250.00" else "350.00"
        assertEquals(listOf("2000.00", "6000.00", total), row)
        // Without the customer's limits, the bank's apply.
        val third = payment()
        assess(request(paymentId = third, amount = "10.00", tenant = "sbkb"))
        assertEquals(
            listOf("3000.00", "6000.00", "10.00"),
            jdbc
                .sql("SELECT limit_per_payment, limit_daily, daily_total FROM risk_assessments WHERE payment_id = :p")
                .param("p", third)
                .query { rs, _ -> (1..3).map { rs.getBigDecimal(it).toPlainString() } }
                .single(),
        )
    }

    @Test
    fun `three failed checks in an hour are FF-08 and weigh on the next payment`() {
        val dev = device()
        fun fail(code: String) = mapper.readTree(
            mvc.post("/internal/v1/risk/face-check-failures") {
                header("Idempotency-Key", UUID.randomUUID().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"tenant_id":"sbka","device_id":"$dev","code":"$code"}"""
            }.andExpect { status { isAccepted() } }.andReturn().response.contentAsString,
        )
        assertEquals("false", fail("REPLAY")["counted"].asText())
        assertEquals("FF-07", fail("EVIDENCE_MATCH_LOW")["fraud_type"].asText())
        assertEquals("FF-05", fail("EVIDENCE_CAMERA_NOT_REAL")["fraud_type"].asText())
        val third = fail("EVIDENCE_MATCH_LOW")
        assertEquals("FF-08" to 3, third["fraud_type"].asText() to third["failed_checks_1h"].asInt())
        val a = assess(request(device = dev))
        assertEquals("FF-08", a["fraud_type"].asText())
        assertTrue(a["reasons"].any { it["code"].asText() == "FAILED_CHECKS_1H" })
        assertEquals(
            3,
            jdbc.sql(
                "SELECT count(*) FROM outbox WHERE aggregate_id = :d AND event_type = 'FACE_CHECK_COMPLETED'",
            ).param("d", dev).query(Long::class.java).single(),
        )
    }

    @Test
    fun `the shadow model scores afterwards and is only logged`() {
        val pay = payment()
        val a = assess(request(paymentId = pay))
        assertEquals("LOW", a["band"].asText()) // the shadow's 0.5 decides nothing
        var shadowEvent: JsonNode? = null
        repeat(50) {
            shadowEvent = events(pay, "SHADOW_SCORED").firstOrNull()
            if (shadowEvent == null) Thread.sleep(50)
        }
        val s = shadowEvent!!
        assertEquals(
            listOf("lgbm-shadow", "50", "MEDIUM", "LOW"),
            listOf(s["shadow_model_version"], s["shadow_score"], s["shadow_band"], s["band"]).map {
                it.asText()
            },
        )
    }

    @Test
    fun `requests that break the contract are refused`() {
        assess(request(amount = "40.5"), status = 400)
        assess(request(tenant = "nobank"), status = 422)
        assess(request().replace("\"pos_nfc_qr\"", "\"fax\""), status = 400)
        assess(request().replace("\"step_up\":false,", ""), status = 400)
        assess(request().replace("ILS", "GBP"), status = 422)
        assess(request().replace("\"camera_integrity\":\"real\"", "\"camera_integrity\":\"webcam\""), status = 400)
        assess(request().replace("\"capture\":400", "\"selfie\":400"), status = 400)
        assess(request().replace("\"liveness_score\":0.98", "\"liveness_score\":1.5"), status = 400)
        // An older payment request service sends the two scores only.
        assess(request().replace(Regex(",\"liveness_score\".*}}\\s*}", RegexOption.DOT_MATCHES_ALL), "}}"))
        mvc.post("/internal/v1/risk/assessments") {
            contentType = MediaType.APPLICATION_JSON
            content = request()
        }.andExpect { status { isBadRequest() } }
        mvc.get("/internal/v1/risk/assessments/${payment()}").andExpect { status { isNotFound() } }
    }

    @Test
    fun `health and readiness probes are up`() {
        mvc.get("/actuator/health/readiness").andExpect { status { isOk() } }
        mvc.get("/actuator/health/liveness").andExpect { status { isOk() } }
    }
}
