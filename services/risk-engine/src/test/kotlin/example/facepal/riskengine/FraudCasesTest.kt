package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.util.UUID

/** Fraud cases: create, timeline, closing with a checker, reopening, the report draft (ADR-0041). */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "risk.escalation-interval=1h"])
@AutoConfigureMockMvc
class FraudCasesTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_fraud_cases_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()

        const val GW = "/internal/gateway/v1/fraud"
        const val SHA = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"
    }

    private val mapper = ObjectMapper()

    private fun assess(probability: Double, amount: String): String {
        live.probability = probability
        val pay = "pay_" + Ids.ulid()
        mvc.post("/internal/v1/risk/assessments") {
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"payment_id":"$pay","tenant_id":"sbka","merchant_id":"M-12345","amount":"$amount","currency":"ILS",
                "channel":"pos_nfc_qr","fpid":"fp_c${UUID.randomUUID().toString().take(8)}",
                "device_id":"dev_c${UUID.randomUUID().toString().replace("-", "").take(20)}","step_up":false,
                "face_check":{"match_score":0.96,"deepfake_score":0.01}}"""
        }.andExpect { status { isCreated() } }
        return pay
    }

    private fun alertOf(payment: String): String =
        jdbc.sql("SELECT id FROM fraud_alerts WHERE payment_id = :p").param("p", payment).query(String::class.java).single()

    private fun read(path: String, tenant: String = "sbka", status: Int = 200): JsonNode = mapper.readTree(
        mvc.get(java.net.URI.create(path)) { header("X-FacePal-Tenant", tenant) }
            .andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    private fun write(
        method: String,
        path: String,
        body: String,
        status: Int,
        actor: String? = "u_fra_1",
        base: String = "FRA",
        checker: Pair<String, String>? = null,
        key: String = UUID.randomUUID().toString(),
    ): JsonNode {
        val result = if (method == "PATCH") {
            mvc.patch(path) { setup(body, actor, base, checker, key) }
        } else {
            mvc.post(path) { setup(body, actor, base, checker, key) }
        }
        return mapper.readTree(result.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString)
    }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.setup(
        body: String,
        actor: String?,
        base: String,
        checker: Pair<String, String>?,
        key: String,
    ) {
        header("X-FacePal-Tenant", "sbka")
        header("Idempotency-Key", key)
        actor?.let {
            header("X-FacePal-Actor-Sub", it)
            header("X-FacePal-Actor-Base", base)
        }
        checker?.let {
            header("X-FacePal-Checker-Sub", it.first)
            header("X-FacePal-Checker-Base", it.second)
        }
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private fun create(
        payments: List<String>,
        alerts: List<String> = emptyList(),
        status: Int = 201,
        key: String = UUID.randomUUID().toString(),
    ) = write(
        "POST",
        "$GW/cases",
        mapper.writeValueAsString(
            mapOf("payment_ids" to payments, "alert_ids" to alerts, "title" to "Card testing at M-12345", "note" to "customer called"),
        ),
        status,
        key = key,
    )

    private fun entry(id: String, body: String, status: Int = 201) = write("POST", "$GW/cases/$id/entries", body, status)

    @Test
    fun `FD-04 a case groups payments and alerts, derives the parties, and keeps the note out of events`() {
        val a = assess(0.95, "120.00")
        val b = assess(0.8, "80.50")
        val other = "pay_" + Ids.ulid()
        val key = UUID.randomUUID().toString()
        val case = create(listOf(a, b, other, a), alerts = listOf(alertOf(a)), key = key)
        val id = case["id"].asText()
        assertTrue(id.startsWith("fcs_"))
        assertEquals("OPEN", case["status"].asText())
        assertEquals(listOf(a, b, other).sorted(), case["payment_ids"].map { it.asText() }, "each payment once")
        assertEquals(listOf(alertOf(a)), case["alert_ids"].map { it.asText() })
        assertEquals(listOf("M-12345"), case["parties"]["merchant_ids"].map { it.asText() })
        assertEquals(2, case["parties"]["fpids"].size(), "the FPIDs on both payments' alerts")
        assertEquals(2, case["parties"]["device_ids"].size())
        assertEquals("u_fra_1", case["created_by"].asText())
        assertEquals(listOf("created"), case["entries"].map { it["kind"].asText() })
        assertEquals("customer called", case["entries"][0]["text"].asText())
        assertEquals(case, create(listOf(a, b, other, a), alerts = listOf(alertOf(a)), key = key), "a repeat answers the same case")

        assertEquals(id, read("$GW/alerts?status=NEW")["items"].first { it["payment_id"].asText() == a }["case_id"].asText())
        assertEquals(id, read("$GW/cases?status=OPEN")["items"].first()["id"].asText())
        assertFalse(read("$GW/cases")["items"].first().has("entries"), "lists carry no timeline")
        read("$GW/cases/$id", tenant = "sbkb", status = 404)
        create(listOf(b), alerts = listOf(alertOf(a)), status = 409) // the alert is in a case already
        create((1..501).map { "pay_" + Ids.ulid() }, status = 400)
        write("POST", "$GW/cases", """{"payment_ids":["$a"]}""", 403, actor = null)
        write("POST", "$GW/cases", """{"payment_ids":["$a"],"image":"x"}""", 400)

        val events = jdbc.sql("SELECT payload FROM outbox WHERE aggregate_id = :c").param("c", id).query(String::class.java).list()
        assertEquals(1, events.size)
        assertEquals("FRAUD_CASE_UPDATED", mapper.readTree(events[0])["type"].asText())
        assertFalse(events[0].contains("customer called"), "notes may name the customer")
    }

    @Test
    fun `FD-05 notes, tasks, evidence references and links build the timeline`() {
        val a = assess(0.95, "50.00")
        val id = create(listOf(a))["id"].asText()
        entry(id, """{"kind":"note","text":"spoke to the merchant"}""")
        val task = entry(id, """{"kind":"task","text":"ask the bank for the CCTV"}""")
        assertEquals(1, task["open_tasks"].asInt())
        val taskId = task["entries"].last()["id"].asText()
        assertFalse(task["entries"].last()["done"].asBoolean())
        entry(id, """{"kind":"task_done","task_id":"fce_${Ids.ulid()}"}""", status = 404)
        val done = entry(id, """{"kind":"task_done","task_id":"$taskId","text":"received"}""")
        assertEquals(0, done["open_tasks"].asInt())
        assertTrue(done["entries"].first { it["id"].asText() == taskId }["done"].asBoolean())
        entry(id, """{"kind":"task_done","task_id":"$taskId"}""", status = 409)
        entry(id, """{"kind":"note"}""", status = 400)
        entry(id, """{"kind":"evidence","evidence":{"name":"cctv.mp4","reference":"dms://case/1/cctv","sha256":"abc"}}""", status = 400)
        val ev = entry(id, """{"kind":"evidence","evidence":{"name":"cctv.mp4","reference":"dms://case/1/cctv","sha256":"$SHA"}}""")
        assertEquals("dms://case/1/cctv", ev["entries"].last()["evidence"]["reference"].asText())
        val extra = "pay_" + Ids.ulid()
        val linked = entry(id, """{"kind":"link","payment_ids":["$extra"],"parties":{"merchant_ids":["M-99999"]}}""")
        assertTrue(extra in linked["payment_ids"].map { it.asText() })
        assertTrue("M-99999" in linked["parties"]["merchant_ids"].map { it.asText() })
        assertEquals(listOf("created", "note", "task", "task_done", "evidence", "link"), linked["entries"].map { it["kind"].asText() })
        entry(id, """{"kind":"link"}""", status = 400)
        entry(id, """{"kind":"created"}""", status = 400)
    }

    @Test
    fun `FD-06 closing needs a checker, confirming fraud closes the alerts, only a fraud manager reopens`() {
        val a = assess(0.95, "300.00")
        val id = create(listOf(a), alerts = listOf(alertOf(a)))["id"].asText()
        val path = "$GW/cases/$id"
        write("PATCH", path, """{"status":"INVESTIGATING"}""", 200)
        val fraud = """{"status":"CONFIRMED_FRAUD","closure_reason":"FF-09","note":"confirmed with the customer"}"""
        assertEquals("CHECKER_REQUIRED", write("PATCH", path, fraud, 403)["code"].asText())
        write("PATCH", path, fraud, 403, checker = "u_fra_2" to "FRA")
        assertEquals("CHECKER_IS_MAKER", write("PATCH", path, fraud, 403, checker = "u_fra_1" to "FRM")["code"].asText())
        write("PATCH", path, """{"status":"CONFIRMED_FRAUD"}""", 400, checker = "u_frm_1" to "FRM")
        val closed = write("PATCH", path, fraud, 200, checker = "u_frm_1" to "FRM")
        assertEquals("CONFIRMED_FRAUD", closed["status"].asText())
        assertEquals("FF-09", closed["closure_reason"].asText())
        assertEquals("u_frm_1", closed["approver"].asText())
        assertTrue(closed.has("closed_at"))
        assertEquals(
            "CLOSED_FRAUD",
            read("$GW/alerts?status=CLOSED_FRAUD")["items"].single()["status"].asText(),
            "the case's alert follows",
        )

        entry(id, """{"kind":"note","text":"late note"}""", status = 409)
        write("PATCH", path, """{"status":"CLOSED","closure_reason":"GENUINE"}""", 409)
        assertEquals("REOPEN_NEEDS_FRAUD_MANAGER", write("PATCH", path, """{"status":"INVESTIGATING"}""", 403)["code"].asText())
        val reopened = write("PATCH", path, """{"status":"INVESTIGATING","note":"new evidence"}""", 200, actor = "u_frm_1", base = "FRM")
        assertEquals("INVESTIGATING", reopened["status"].asText())
        assertFalse(reopened.has("closed_at"))
        assertFalse(reopened.has("closure_reason"))
        write("PATCH", path, """{"status":"CLOSED","closure_reason":"FF-09"}""", 400, checker = "u_cmp_1" to "CMP")
        val insufficient = """{"status":"CLOSED","closure_reason":"INSUFFICIENT_EVIDENCE"}"""
        assertEquals("CHECKER_REQUIRED", write("PATCH", path, insufficient, 403)["code"].asText(), "closing either way needs a checker")
        val genuine = write("PATCH", path, insufficient, 200, checker = "u_cmp_1" to "CMP")
        assertEquals("CLOSED", genuine["status"].asText())
        assertEquals(
            listOf("INVESTIGATING", "CONFIRMED_FRAUD", "INVESTIGATING", "CLOSED"),
            genuine["entries"].filter { it["kind"].asText() == "status" }.map { it["status"].asText() },
        )
    }

    @Test
    fun `FD-10 referring a case answers the report draft from the engine's own records`() {
        val a = assess(0.95, "120.00")
        val b = assess(0.8, "80.50")
        val unknown = "pay_" + Ids.ulid()
        val id = create(listOf(a, b, unknown))["id"].asText()
        val key = UUID.randomUUID().toString()
        val draft = write("POST", "$GW/cases/$id/referrals", """{"note":"for the MLRO"}""", 201, key = key)
        assertEquals(id, draft["case_id"].asText())
        assertEquals("OPEN", draft["case_status"].asText())
        val byId = draft["payments"].associateBy { it["payment_id"].asText() }
        assertEquals("120.00", byId.getValue(a)["amount"].asText())
        assertEquals("M-12345", byId.getValue(b)["merchant_id"].asText())
        assertEquals("CRITICAL", byId.getValue(a)["band"].asText())
        assertFalse(byId.getValue(unknown).has("amount"), "a payment the engine never assessed has its ID only")
        assertEquals(listOf("ILS" to "200.50"), draft["totals"].map { it["currency"].asText() to it["amount"].asText() })
        assertEquals(listOf("created", "referral"), draft["timeline"].map { it["kind"].asText() })
        assertFalse(draft.toString().contains("account"), "never an account")
        assertEquals(draft, write("POST", "$GW/cases/$id/referrals", """{"note":"for the MLRO"}""", 201, key = key))
        assertTrue(read("$GW/cases/$id").has("referred_at"))
    }
}
