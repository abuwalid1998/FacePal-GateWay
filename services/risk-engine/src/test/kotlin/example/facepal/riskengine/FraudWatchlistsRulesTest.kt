package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.AccountFingerprint
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.LocalPostgres
import example.facepal.data.Outbox
import example.facepal.riskengine.api.Rules
import example.facepal.riskengine.policy.PolicyError
import example.facepal.riskengine.policy.RulePolicies
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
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
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.UUID

/** Watchlists matched at assessment (FD-07) and approved rule changes (FD-08), ADR-0041. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "risk.escalation-interval=1h"])
@AutoConfigureMockMvc
class FraudWatchlistsRulesTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val outbox: Outbox,
    @Autowired val idempotency: IdempotentResponses,
    @Autowired val tx: TransactionTemplate,
) {
    companion object {
        val live = FakeModelServer()

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            LocalPostgres.register(r, "risk_engine_fraud_rules_test")
            r.add("spring.data.redis.port") { LocalRedis.port }
            r.add("risk.tenants-dir") { Fixtures.tenantsDir.path }
            r.add("risk.features-file") { Fixtures.featuresFile.path }
            r.add("risk.model-url") { live.url }
        }

        @JvmStatic
        @AfterAll
        fun stop() = live.close()

        const val GW = "/internal/gateway/v1/fraud"
    }

    private val mapper = ObjectMapper()

    private fun assess(fpid: String, device: String, merchant: String = "M-12345", account: String? = null): JsonNode {
        live.probability = 0.05
        val pay = "pay_" + Ids.ulid()
        return mapper.readTree(
            mvc.post("/internal/v1/risk/assessments") {
                header("Idempotency-Key", UUID.randomUUID().toString())
                contentType = MediaType.APPLICATION_JSON
                content = """{"payment_id":"$pay","tenant_id":"sbka","merchant_id":"$merchant","amount":"20.00","currency":"ILS",
                    "channel":"pos_nfc_qr","fpid":"$fpid","device_id":"$device","step_up":false,${account?.let {
                    "\"account_fingerprint\":\"$it\","
                } ?: ""}
                    "face_check":{"match_score":0.96,"deepfake_score":0.01}}"""
            }.andExpect { status { isCreated() } }.andReturn().response.contentAsString,
        )
    }

    private fun read(path: String): JsonNode = mapper.readTree(
        mvc.get(path) { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
    )

    private fun putLists(body: String, status: Int = 200, actor: String = "u_fra_1"): JsonNode = mapper.readTree(
        mvc.put("$GW/watchlists") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", actor)
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    private fun propose(body: String, status: Int, checker: Pair<String, String>? = "u_frm_1" to "FRM"): JsonNode = mapper.readTree(
        mvc.post("$GW/rules/proposals") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", UUID.randomUUID().toString())
            header("X-FacePal-Actor-Sub", "u_fra_1")
            header("X-FacePal-Actor-Base", "FRA")
            checker?.let {
                header("X-FacePal-Checker-Sub", it.first)
                header("X-FacePal-Checker-Base", it.second)
            }
            contentType = MediaType.APPLICATION_JSON
            content = body
        }.andExpect { status { isEqualTo(status) } }.andReturn().response.contentAsString,
    )

    private fun hits(): List<JsonNode> = read("$GW/alerts?type=WATCHLIST_HIT")["items"].toList()

    private fun rule(id: String): JsonNode = read("$GW/rules?limit=200")["items"].first { it["id"].asText() == id }

    @Test
    fun `FD-07 a watched device, FPID or merchant raises a P2 alert at assessment, an expired entry does not`() {
        val device = "dev_w" + UUID.randomUUID().toString().replace("-", "").take(20)
        val fpid = "fp_w" + UUID.randomUUID().toString().take(8)
        val later = Instant.now().plusSeconds(3600).toString()
        val lists = putLists(
            """{"entries":[{"kind":"device","value":"$device","reason":"reported stolen","expires_at":"$later"},
                {"kind":"fpid","value":"$fpid"}]}""",
        )
        assertEquals(listOf("device", "fpid"), lists["entries"].map { it["kind"].asText() })
        assertEquals("u_fra_1", lists["entries"][0]["added_by"].asText())
        assertEquals(listOf(device), lists["devices"].map { it.asText() }, "the deprecated lists still answer")

        assess("fp_w_other", device)
        val hit = hits().single()
        assertEquals(listOf("P2", "device", "NEW"), listOf("priority", "watchlist_kind", "status").map { hit[it].asText() })
        assess("fp_w_other2", "dev_w_unwatched_000000001")
        assertEquals(1, hits().size, "no hit for what is not watched")
        assess(fpid, "dev_w_unwatched_000000002")
        assertEquals(listOf("device", "fpid"), hits().map { it["watchlist_kind"].asText() }.sorted())

        // A new list keeps who added what stayed; the deprecated lists alone are read as entries.
        val kept =
            putLists("""{"entries":[{"kind":"device","value":"$device"},{"kind":"merchant","value":"M-77777"}]}""", actor = "u_frm_1")
        assertEquals("u_fra_1", kept["entries"].first { it["kind"].asText() == "device" }["added_by"].asText())
        assertEquals("u_frm_1", kept["entries"].first { it["kind"].asText() == "merchant" }["added_by"].asText())
        assertEquals(listOf("M-77777"), putLists("""{"merchants":["M-77777"]}""")["merchants"].map { it.asText() })

        jdbc.sql(
            """
            INSERT INTO fraud_watchlist (tenant_id, kind, value, expires_at, added_at, added_by)
            VALUES ('sbka', 'device', 'dev_w_expired_0000000001', now() - interval '1 minute', now() - interval '1 day', 'u_fra_1')
            """.trimIndent(),
        ).update()
        assertFalse(read("$GW/watchlists")["devices"].map { it.asText() }.contains("dev_w_expired_0000000001"))
        val before = hits().size
        assess("fp_w_other3", "dev_w_expired_0000000001")
        assertEquals(before, hits().size, "an expired entry is ignored")

        // What left the list is kept with who removed it and when (RP-18); what stayed is not.
        val gone = jdbc.sql("SELECT kind, value, added_by, removed_by FROM fraud_watchlist_removed WHERE tenant_id = 'sbka'")
            .query { rs, _ -> (1..4).map { rs.getString(it) } }.list()
        assertTrue(listOf("fpid", fpid, "u_fra_1", "u_frm_1") in gone, "$gone")
        assertTrue(listOf("device", device, "u_fra_1", "u_fra_1") in gone, "$gone")
        assertFalse(gone.any { it[1] == "M-77777" })

        putLists("""{"entries":[{"kind":"account","value":"acct_tok_1"}]}""", status = 400)
        putLists("""{"entries":[{"kind":"device","value":"$device"},{"kind":"device","value":"$device"}]}""", status = 400)
        putLists("""{"entries":[{"kind":"device","value":"$device","expires_at":"2020-01-01T00:00:00Z"}]}""", status = 400)
    }

    @Test
    fun `FD-07 a watched account raises a P2 alert by its fingerprint, and RP-18 counts its hits`() {
        val account = AccountFingerprint.of("sbka", "acct_tok_watched")
        val other = AccountFingerprint.of("sbka", "acct_tok_other")
        putLists("""{"entries":[{"kind":"account","value":"$account","reason":"mule account"}]}""")
        val before = hits().size
        assess("fp_acc_1", "dev_acc_00000000000000001", account = other)
        assertEquals(before, hits().size)
        val pay = assess("fp_acc_2", "dev_acc_00000000000000002", account = account)["payment_id"].asText()
        val hit = hits().single { it["payment_id"].asText() == pay }
        assertEquals(listOf("P2", "account"), listOf("priority", "watchlist_kind").map { hit[it].asText() })
        assertFalse(hit.toString().contains(account), "the alert names the kind, not the account")

        val today = java.time.LocalDate.now(java.time.ZoneOffset.UTC)
        val report = read("/internal/gateway/v1/reports/RP-18?from=${today.minusDays(1)}&to=${today.plusDays(1)}")
        val row = report["rows"].single { it[0].asText() == "account" }
        assertEquals("1", row[2].asText())
        assertNotEquals(account, row[1].asText(), "masked")
        putLists("""{"entries":[]}""")
    }

    @Test
    fun `CU-04 the vault reads the bank's limits with its approved changes`() {
        fun limits() = read("/internal/v1/risk/limits")["limits"]["USD"]
        assertEquals("1400.00", limits()["max_payment"].asText())
        propose("""{"rule_id":"limits.USD.max_payment","proposed_value":"900.00"}""", 201)
        assertEquals("900.00", limits()["max_payment"].asText())
        mvc.get("/internal/v1/risk/limits") { header("X-FacePal-Tenant", "nobody") }.andExpect { status { isNotFound() } }
    }

    @Test
    fun `FD-08 FacePal's answer in the tenant file decides a waiting model-level change, once`() {
        fun waiting(value: String) = propose("""{"rule_id":"bands.critical_from","proposed_value":"$value"}""", 201)["id"].asText()
        val yes = waiting("86")
        val no = waiting("84")
        val untouched = waiting("82")
        val dir = java.nio.file.Files.createTempDirectory("tenants").toFile()
        java.io.File(Fixtures.tenantsDir, "sbka.yaml").readText().let {
            java.io.File(dir, "sbka.yaml").writeText(
                "$it\nrule_decisions:\n  - { proposal: $yes, decision: approved }\n  - { proposal: $no, decision: rejected }\n",
            )
        }
        val clock = java.time.Clock.systemUTC()
        val policies = RulePolicies(RulePolicies.load(dir), jdbc, clock)
        val rules = Rules(jdbc, outbox, idempotency, mapper, clock, policies)
        repeat(2) { rules.decide(tx) }
        fun status(id: String) =
            jdbc.sql("SELECT status FROM fraud_rule_proposals WHERE id = :id").param("id", id).query(String::class.java).single()
        assertEquals(listOf("APPROVED", "REJECTED", "AWAITING_FACEPAL"), listOf(yes, no, untouched).map(::status))
        assertEquals("86", policies.overrides("sbka")["bands.critical_from"])
        assertEquals(86, policies.of("sbka")!!.bands.criticalFrom)
        val events = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FRAUD_RULE_CHANGED'").query(String::class.java).list()
        assertEquals(1, events.count { mapper.readTree(it)["rule_id"].asText() == "bands.critical_from" }, "applied once")
        jdbc.sql("DELETE FROM fraud_rule_overrides WHERE rule_id = 'bands.critical_from'").update()

        java.io.File(dir, "sbka.yaml").appendText("  - { proposal: frp_x, decision: maybe }\n")
        assertThrows(PolicyError::class.java) { RulePolicies.load(dir) }
    }

    @Test
    fun `FD-08 an approved bank-level change applies at once within FacePal's limits, a model-level one waits`() {
        val velocity = rule("rules.velocity_points")
        assertEquals(
            listOf("20", "points", "bank", "higher", "20"),
            listOf("value", "unit", "level", "stricter", "facepal_limit").map {
                velocity[it].asText()
            },
        )
        val max = rule("limits.ILS.max_payment")
        assertEquals(listOf("5000.00", "ILS", "amount"), listOf("value", "currency", "unit").map { max[it].asText() })
        assertFalse(max.has("threshold"), "an amount is never a number")
        val versionBefore = assess("fp_r1", "dev_r_0000000000000000001")["rules_version"].asText()

        propose("""{"rule_id":"rules.velocity_points","proposed_value":"35"}""", 403, checker = null)
        propose("""{"rule_id":"rules.velocity_points","proposed_value":"35"}""", 403, checker = "u_fra_2" to "FRA")
        propose("""{"rule_id":"rules.velocity_points","proposed_value":"35"}""", 403, checker = "u_fra_1" to "FRM")
        assertEquals(
            "RULE_OUTSIDE_FACEPAL_LIMITS",
            propose("""{"rule_id":"rules.velocity_points","proposed_value":"10"}""", 422)["code"].asText(),
        )
        propose("""{"rule_id":"rules.velocity_points","proposed_value":"35.5"}""", 400)
        propose("""{"rule_id":"no.such.rule","proposed_value":"35"}""", 404)

        val ok = propose("""{"rule_id":"rules.velocity_points","proposed_value":"35","justification":"card testing wave"}""", 201)
        assertEquals(
            listOf("APPROVED", "35", "u_fra_1", "u_frm_1"),
            listOf("status", "proposed_value", "proposed_by", "approved_by").map {
                ok[it].asText()
            },
        )
        assertEquals(35, ok["proposed_threshold"].asInt())
        assertEquals("35", rule("rules.velocity_points")["value"].asText())
        assertNotEquals(
            versionBefore,
            assess("fp_r2", "dev_r_0000000000000000002")["rules_version"].asText(),
            "decisions name the new rules",
        )
        val event = jdbc.sql("SELECT payload FROM outbox WHERE event_type = 'FRAUD_RULE_CHANGED'").query(String::class.java).list()
            .first { it.contains("rules.velocity_points") }
        assertEquals("rules.velocity_points", mapper.readTree(event)["rule_id"].asText())
        assertFalse(event.contains("card testing"))

        val amount = propose("""{"rule_id":"limits.ILS.max_payment","proposed_value":"4000","currency":"ILS"}""", 201)
        assertEquals("4000.00", amount["proposed_value"].asText())
        assertEquals(400000L, amount["proposed_threshold"].asLong(), "minor units, never a fraction")
        assertEquals("4000.00", rule("limits.ILS.max_payment")["value"].asText())
        propose("""{"rule_id":"limits.ILS.max_payment","proposed_value":"4000","currency":"USD"}""", 400)
        propose("""{"rule_id":"limits.ILS.max_payment","proposed_value":"6000.00"}""", 422)
        assertEquals("30", propose("""{"rule_id":"rules.night_points","proposed_threshold":30}""", 201)["proposed_value"].asText())

        val model = propose("""{"rule_id":"bands.high_from","proposed_value":"65"}""", 201)
        assertEquals("AWAITING_FACEPAL", model["status"].asText())
        assertEquals("70", rule("bands.high_from")["value"].asText(), "a model-level change waits for FacePal")
        propose("""{"rule_id":"bands.high_from","proposed_value":"75"}""", 422)
        assertTrue(read("$GW/rules?limit=5")["next_cursor"].isTextual)
    }
}
