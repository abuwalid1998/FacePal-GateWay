package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.util.UUID

/** The face checks the dashboard reads through gateway-api (ADR-0040), named by BRD FC IDs. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false"])
@AutoConfigureMockMvc
class FaceChecksTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_face_checks_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()

        const val GW = "/internal/gateway/v1"
    }

    private val mapper = ObjectMapper()

    @BeforeEach
    fun reset() {
        live.probability = 0.05
        jdbc.sql("DELETE FROM face_checks").update()
    }

    private fun device() = "dev_f" + UUID.randomUUID().toString().replace("-", "").take(20)

    private fun context(match: Double = 0.96, model: String = "Pixel 9", sdk: String = "1.0.0", settings: Any? = null) =
        """{${settings?.let {
            "\"settings_version\":$it,"
        } ?: ""}"match_score":$match,"deepfake_score":0.01,"liveness_score":0.98,"rppg_score":0.8,"rppg_pulse":true,
        "camera_integrity":"real","attestation":"passed","rooted":false,"model_version":"facereader-2026.11",
        "sdk_version":"$sdk","device_model":"$model","os_version":"15","durations_ms":{"capture":400,"match":120}}"""

    private fun assess(
        probability: Double,
        device: String = device(),
        model: String = "Pixel 9",
        sdk: String = "1.0.0",
        settings: Int? = null,
    ): String {
        live.probability = probability
        val pay = "pay_" + Ids.ulid()
        mvc.post("/internal/v1/risk/assessments") {
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment_id":"$pay","tenant_id":"sbka","merchant_id":"M-12345","amount":"40.00","currency":"ILS",
                "channel":"pos_nfc_qr","fpid":"fp_f${UUID.randomUUID().toString().take(8)}","device_id":"$device","step_up":false,
                "face_check":${context(model = model, sdk = sdk, settings = settings)}}"""
        }.andExpect { status { isCreated() } }
        Thread.sleep(3) // newest first is by time; keep the checks a few milliseconds apart
        return pay
    }

    private fun fail(code: String, faceCheck: String? = null, device: String = device(), key: String = UUID.randomUUID().toString()) {
        val fc = faceCheck?.let { ""","face_check":$it""" } ?: ""
        mvc.post("/internal/v1/risk/face-check-failures") {
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = """{"tenant_id":"sbka","device_id":"$device","payment_id":"pay_${Ids.ulid()}","code":"$code"$fc}"""
        }.andExpect { status { isAccepted() } }
        Thread.sleep(3)
    }

    private fun read(path: String, tenant: String = "sbka", status: Int = 200): JsonNode = mapper.readTree(
        mvc.get(java.net.URI.create(path)) { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    private fun items(query: String = ""): List<JsonNode> = read("$GW/face-checks$query")["items"].toList()

    /** Six checks, oldest first: passed, step-up, blocked by risk, failed match, blocked camera, unreadable. */
    private fun day() {
        assess(0.05)
        assess(0.5)
        assess(0.95, model = "Galaxy S24")
        fail("EVIDENCE_MATCH_LOW", context(match = 0.41))
        fail("EVIDENCE_CAMERA_NOT_REAL", context(sdk = "0.9.0"))
        fail("EVIDENCE_MALFORMED")
        fail("REPLAY") // not a face check: nothing is listed
    }

    @Test
    fun `CU-02 CU-05 a customer's devices filter the checks, one or several`() {
        val phone = device()
        val tablet = device()
        assess(0.05, device = phone)
        fail("EVIDENCE_MATCH_LOW", context(match = 0.41), device = phone)
        assess(0.05, device = tablet)
        assertEquals(2, items("?device_id=$phone").size)
        assertEquals(3, items("?device_id=$phone&device_id=$tablet").size)
        assertEquals(3, items("?device_id=$phone,$tablet").size)
        assertEquals(1, items("?device_id=$phone&result=failed").size)
        assertEquals(0, items("?device_id=dev_nobody").size)
        val many = (1..21).joinToString("&") { "device_id=dev_$it" }
        read("$GW/face-checks?$many", status = 400)
    }

    @Test
    fun `FC-01 every check is listed newest first with its scores and context, and the filters combine`() {
        day()
        val all = items()
        assertEquals(
            listOf("failed", "blocked", "failed", "blocked", "step_up", "passed"),
            all.map { it["result"].asText() },
        )
        val passed = all.last()
        assertEquals(0.96, passed["scores"]["match"].asDouble())
        assertEquals("real", passed["camera_integrity"].asText())
        assertEquals("Pixel 9", passed["device"]["model"].asText())
        assertEquals(400, passed["durations_ms"]["capture"].asInt())
        assertTrue(passed["rppg_pulse"].asBoolean())
        assertEquals("RISK_CRITICAL", all[3]["reason_code"].asText())

        assertEquals(4, items("?result=failed,blocked").size)
        assertEquals(1, items("?result=failed,blocked&device_model=Pixel%209&match_max=0.5").size)
        assertEquals(1, items("?sdk_version=0.9.0").size)
        assertEquals(1, items("?device_model=Galaxy%20S24").size)
        assertEquals(2, items("?match_min=0.9&liveness_min=0.9&deepfake_max=0.05&result=passed,step_up").size)
        assertEquals(0, items("?from=2030-01-01T00:00:00Z").size)

        // Pages of two follow on without repeats.
        val seen = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = read("$GW/face-checks?limit=2" + (cursor?.let { "&cursor=$it" } ?: ""))
            seen += page["items"].map { it["id"].asText() }
            cursor = page["next_cursor"]?.takeUnless { it.isNull }?.asText()
        } while (cursor != null)
        assertEquals(all.map { it["id"].asText() }, seen)

        for (bad in listOf(
            "result=lost",
            "fraud_type=FF-10",
            "match_min=1.5",
            "match_min=0.9&match_max=0.1",
            "from=yesterday",
            "cursor=bm90LWEtY3Vyc29y",
        )) {
            read("$GW/face-checks?$bad", status = 400)
        }
    }

    @Test
    fun `FC-02 a failed check names its failing step and is read by its ID, by its own bank only`() {
        day()
        val all = items()
        val match = read("$GW/face-checks/${all[2]["id"].asText()}")
        assertEquals(
            listOf("failed", "match", "EVIDENCE_MATCH_LOW"),
            listOf("result", "failed_step", "reason_code").map {
                match[it].asText()
            },
        )
        assertEquals(0.41, match["scores"]["match"].asDouble())
        assertEquals("capture", all[1]["failed_step"].asText())
        assertEquals(listOf("failed", "signing"), listOf(all[0]["result"].asText(), all[0]["failed_step"].asText()))
        assertFalse(all[0].has("scores"), "an unreadable record has no scores")
        // Blocked by risk after a passed face check: no step failed.
        assertFalse(all[3].has("failed_step"))

        read("$GW/face-checks/${match["id"].asText()}", tenant = "sbkb", status = 404)
        read("$GW/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D", status = 404)
        read("$GW/face-checks/not-an-id", status = 404)
    }

    @Test
    fun `FC-03 a refused check is in the face fraud queue as soon as the phone has its answer, with its FF code`() {
        day()
        val queue = items("?fraud_only=true")
        assertEquals(listOf("FF-05", "FF-07"), queue.map { it["fraud_type"].asText() })
        val d = device()
        repeat(3) { fail("EVIDENCE_MATCH_LOW", context(match = 0.3), device = d) }
        assertEquals("FF-08", items("?fraud_only=true").first()["fraud_type"].asText(), "repeats on one device are FF-08")
        assertEquals(4, items("?fraud_type=FF-08,FF-07").size)
    }

    @Test
    fun `FC-04 statistics count by result, failing step, FF code, device model and SDK version`() {
        day()
        val s = read("$GW/face-check-stats")
        assertEquals(6, s["total"].asInt())
        assertEquals(mapOf("blocked" to 2, "failed" to 2, "passed" to 1, "step_up" to 1), counts(s["by_result"]))
        assertEquals(mapOf("capture" to 1, "match" to 1, "signing" to 1), counts(s["by_failed_step"]))
        assertEquals(mapOf("FF-05" to 1, "FF-07" to 1), counts(s["by_fraud_type"]))
        val pixel = s["by_device_model"].first()
        assertEquals(listOf("Pixel 9", "4", "2", "2"), listOf("key", "total", "failed", "fraud").map { pixel[it].asText() })
        assertEquals("1.0.0", s["by_sdk_version"].first()["key"].asText())
        assertEquals(0, read("$GW/face-check-stats?from=2026-01-01T00:00:00Z&to=2026-01-02T00:00:00Z")["total"].asInt())
        read("$GW/face-check-stats?from=2026-01-02T00:00:00Z&to=2026-01-01T00:00:00Z", status = 400)
    }

    private fun counts(n: JsonNode): Map<String, Int> = n.properties().associate { it.key to it.value.asInt() }

    @Test
    fun `FC-05 no answer carries a face image, template or embedding field`() {
        day()
        val forbidden = Regex("(?i)image|template|embedding|photo|selfie|video")
        fun walk(n: JsonNode) {
            n.properties().forEach { (k, v) ->
                assertFalse(forbidden.containsMatchIn(k), k)
                walk(v)
            }
            if (n.isArray) n.forEach(::walk)
        }
        walk(read("$GW/face-checks"))
        walk(read("$GW/face-check-stats"))
    }

    @Test
    fun `FC-06 a label is kept, written as face_check labelled for training, once per key, and needs an acting user`() {
        day()
        val id = items()[2]["id"].asText()
        fun label(body: String, key: String? = "lab-$id", actor: String? = "u-analyst", status: Int = 200) =
            mvc.post("$GW/face-checks/$id/labels") {
                header("X-FacePal-Tenant", "sbka")
                key?.let { header("Idempotency-Key", it) }
                actor?.let { header("X-FacePal-Actor-Sub", it) }
                contentType = MediaType.APPLICATION_JSON
                content = body
            }.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString

        label("""{"label":"confirmed_fraud"}""", actor = null, status = 403)
        label("""{"label":"confirmed_fraud"}""", key = null, status = 400)
        label("""{"label":"maybe"}""", key = "lab-bad", status = 400)
        label("""{"label":"genuine","face":"x"}""", key = "lab-extra", status = 400)
        val first = mapper.readTree(label("""{"label":"confirmed_fraud","note":"customer reported a stolen phone"}"""))
        assertEquals("confirmed_fraud", first["label"].asText())
        assertTrue(first.has("labelled_at"))
        assertFalse(first.has("label_note"), "the note is kept, never answered or sent on")
        assertEquals(first, mapper.readTree(label("""{"label":"confirmed_fraud","note":"customer reported a stolen phone"}""")))

        val events = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FACE_CHECK_LABELLED' AND payload LIKE :id")
            .param("id", "%$id%").query { rs, _ -> mapper.readTree(rs.getString(1)) }.list()
        val e = events.single()
        assertEquals(
            listOf("confirmed_fraud", id, "FF-07", "0.41"),
            listOf("label", "check_id", "fraud_type", "match_score").map {
                e[it].asText()
            },
        )
        assertFalse(e.toString().contains("stolen"), "no free text in events")

        label("""{"label":"genuine"}""", key = "lab-2-$id")
        assertEquals("genuine", read("$GW/face-checks/$id")["label"].asText())
        mvc.post("$GW/face-checks/fc_01JF8Q2K9D4X7M5N3P2R6S8T0D/labels") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", "lab-missing")
            header("X-FacePal-Actor-Sub", "u-analyst")
            contentType = MediaType.APPLICATION_JSON
            content = """{"label":"genuine"}"""
        }.andExpect { status { isNotFound() } }
        assertNull(read("$GW/face-checks/${items()[0]["id"].asText()}")["label"])
    }

    @Test
    fun `IN-09 phones are counted once by the rollout version of their latest check, older SDKs apart`() {
        val a = device()
        val b = device()
        val c = device()
        val old = device()
        assess(0.05, device = a, sdk = "1.4.0", settings = 2)
        assess(0.05, device = a, sdk = "1.5.0", settings = 3) // a's latest: version 3
        assess(0.05, device = b, sdk = "1.5.0", settings = 3)
        fail("EVIDENCE_MATCH_LOW", context(match = 0.41, sdk = "1.5.0", settings = 2), device = c)
        fail("EVIDENCE_MALFORMED", device = c) // nothing read: c stays on version 2
        assess(0.05, device = old, sdk = "1.2.0")
        val stored = jdbc.sql("SELECT settings_version FROM face_checks WHERE device_id = :d ORDER BY created_at DESC LIMIT 1")
            .param("d", a).query(Int::class.java).single()
        assertEquals(3, stored)
        // More than 30 days ago: not counted.
        jdbc.sql(
            "UPDATE face_checks SET created_at = now() - interval '31 days' WHERE id = (SELECT id FROM face_checks ORDER BY created_at LIMIT 1)",
        ).update()
        assess(0.05, sdk = "1.5.0", settings = 1, device = device())
        jdbc.sql(
            "UPDATE face_checks SET created_at = now() - interval '31 days' WHERE id = (SELECT id FROM face_checks ORDER BY created_at DESC LIMIT 1)",
        ).update()

        val s = read("$GW/sdk/devices/summary")
        assertEquals(30, s["days"].asInt())
        assertEquals(4, s["devices"].asInt())
        assertEquals(listOf(3 to 2, 2 to 1), s["by_settings_version"].map { it["version"].asInt() to it["devices"].asInt() })
        assertEquals(1, s["not_reported"].asInt())
        assertEquals(listOf("1.5.0" to 3, "1.2.0" to 1), s["by_sdk_version"].map { it["sdk_version"].asText() to it["devices"].asInt() })
        assertTrue(s.has("as_of"))
        // Another bank sees none of them.
        assertEquals(0, read("$GW/sdk/devices/summary", tenant = "sbkb")["devices"].asInt())
    }

    @Test
    fun `IN-09 a settings version that is not a whole number from 0 is refused`() {
        for (bad in listOf("-1", "\"3\"", "1.5")) {
            mvc.post("/internal/v1/risk/assessments") {
                header("Idempotency-Key", UUID.randomUUID().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"payment_id":"pay_${Ids.ulid()}","tenant_id":"sbka","merchant_id":"M-12345","amount":"40.00","currency":"ILS",
                    "channel":"pos_nfc_qr","fpid":"fp_f1","device_id":"${device()}","step_up":false,
                    "face_check":${context(settings = bad)}}"""
            }.andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `IN-09 face check events name the rollout version, on a refused check and on its label`() {
        val phone = device()
        fail("EVIDENCE_MATCH_LOW", context(match = 0.41, settings = 5), device = phone)
        fun event(type: String) = jdbc.sql("SELECT payload FROM outbox WHERE event_type = :t AND aggregate_id = :d")
            .param("t", type).param("d", phone).query { rs, _ -> mapper.readTree(rs.getString(1)) }.single()
        assertEquals(5, event("FACE_CHECK_COMPLETED")["settings_version"].asInt())
        val id = items("?device_id=$phone").single()["id"].asText()
        mvc.post("$GW/face-checks/$id/labels") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", "lab-sv-$id")
            header("X-FacePal-Actor-Sub", "u-analyst")
            contentType = MediaType.APPLICATION_JSON
            content = """{"label":"confirmed_fraud"}"""
        }.andExpect { status { isOk() } }
        assertEquals(5, event("FACE_CHECK_LABELLED")["settings_version"].asInt())
        // A check from an SDK before ADR-0062 names none.
        val other = device()
        fail("EVIDENCE_CAMERA_NOT_REAL", context(), device = other)
        val e = jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :d").param("d", other)
            .query { rs, _ -> mapper.readTree(rs.getString(1)) }.single()
        assertTrue(e["settings_version"] == null || e["settings_version"].isNull)
    }
}
