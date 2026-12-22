package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Fraud centre's reads and actions (ADR-0041, ADR-0042), named by BRD FD IDs. */
class FraudCentreTest : BffTest() {
    private val alert =
        """{"id":"fa_01JF8Q2K9D4X7M5N3P2R6S8T0D","type":"RISK_CRITICAL","priority":"P1","status":"NEW","payment_id":"pay_1",
           "created_at":"2026-12-12T08:00:00.123Z","score":95,"band":"CRITICAL","amount":"120.00","currency":"ILS",
           "merchant_id":"M-12345","device_id":"dev_01JF8Q2K9D4X7M5N3P2R6S8T0B","fpid":"fp_secret","ack_due_at":"2026-12-12T08:05:00.123Z",
           "resolve_due_at":"2026-12-12T09:00:00.123Z","note":"customer called","tenant_id":"sbkb"}"""

    private val case =
        """{"id":"fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D","status":"OPEN","title":"Card testing","payment_ids":["pay_1"],
           "alert_ids":["fa_01JF8Q2K9D4X7M5N3P2R6S8T0D"],"created_by":"u_fra_1","open_tasks":1,
           "parties":{"fpids":["fp_01JF8Q2K9D4X7M5N3P2R6S8T0A"],"device_ids":["dev_01JF8Q2K9D4X7M5N3P2R6S8T0B"],"merchant_ids":["M-12345"],
           "accounts":["acc_1"]},
           "entries":[{"id":"fce_1","kind":"created","at":"2026-12-12T08:00:00Z","actor":"u_fra_1","text":"customer called"},
                      {"id":"fce_2","kind":"evidence","at":"2026-12-12T08:01:00Z","actor":"u_fra_1",
                       "evidence":{"name":"cctv.mp4","reference":"dms://1","sha256":"${"a".repeat(64)}","content":"AAAA"}}]}"""

    @Test
    fun `FD-01 the alert queue, allow-listed and masked for an auditor, with the actions the roles may start`() {
        gateway.answer("/fraud/alerts", 200, """{"items":[$alert],"next_cursor":null}""")
        signIn("u_fra_fd01", "FRA").get("/api/fraud/alerts?status=NEW,ESCALATED&priority=P1&assignee=none&tenant_id=sbka").andExpect {
            status { isOk() }
            jsonPath("$.items[0].priority") { value("P1") }
            jsonPath("$.items[0].amount") { value("120.00") }
            jsonPath("$.items[0].device_id") { value("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B") }
            jsonPath("$.items[0].note") { value("customer called") }
            jsonPath("$.items[0].fpid") { doesNotExist() }
            jsonPath("$.items[0].tenant_id") { doesNotExist() }
            jsonPath("$.allowed_actions[0]") { value("update_fraud_alert") }
            jsonPath("$.allowed_actions[1]") { value("create_fraud_case") }
        }
        assertEquals("status=NEW%2CESCALATED&priority=P1&assignee=none", gateway.calls.last().query)

        gateway.answer("/fraud/alerts", 200, """{"items":[$alert],"next_cursor":null}""")
        signIn("u_aud_fd01", "AUD").get("/api/fraud/alerts").andExpect {
            status { isOk() }
            jsonPath("$.items[0].device_id") { value("dev_…T0B") }
            jsonPath("$.items[0].note") { doesNotExist() }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        for ((user, role) in listOf("u_ops_fd01" to "OPS", "u_csa_fd01" to "CSA", "u_eng_fd01" to "ENG")) {
            signIn(user, role).get("/api/fraud/alerts").andExpect { status { isForbidden() } }
        }
    }

    @Test
    fun `FD-01 taking an alert runs at once and the reason is the note`() {
        gateway.answer("/fraud/alerts/fa_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, alert)
        signIn("u_fra_fd01b", "FRA").post(
            "/api/actions",
            """{"action":"update_fraud_alert","target":"fa_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"status":"IN_REVIEW"},"reason":"on it"}""",
        ).andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("DONE") }
        }
        val call = gateway.calls.last()
        assertEquals("PATCH", call.method)
        assertEquals("""{"status":"IN_REVIEW","note":"on it"}""", call.body)
        assertFalse(call.headers.keys.any { it.equals("X-FacePal-Checker", ignoreCase = true) })
    }

    @Test
    fun `FD-02 FD-03 the risk panel and the held payments`() {
        gateway.answer(
            "/payments/pay_1/risk",
            200,
            """{"score":72,"band":"HIGH","model_version":"lgbm-1","reasons":["New device: +22"],"action":"HOLD",
               "reason_details":[{"code":"NEW_DEVICE","text":"New device","points":22,"feature":"x"}],"features":[1,2]}""",
        )
        signIn("u_frm_fd02", "FRM").get("/api/payments/pay_1/risk").andExpect {
            status { isOk() }
            jsonPath("$.score") { value(72) }
            jsonPath("$.reasons[0]") { value("New device: +22") }
            jsonPath("$.reason_details[0].points") { value(22) }
            jsonPath("$.reason_details[0].feature") { doesNotExist() }
            jsonPath("$.features") { doesNotExist() }
        }
        signIn("u_ops_fd02", "OPS").get("/api/payments/pay_1/risk").andExpect { status { isForbidden() } }

        gateway.answer(
            "/fraud/holds",
            200,
            """{"items":[{"payment_id":"pay_1","amount":"2500.00","currency":"ILS","risk_band":"HIGH","hold_until":"2026-12-12T08:10:00Z",
               "source_account_ref":"acct_tok_secret"}],"next_cursor":null}""",
        )
        signIn("u_cmp_fd03", "CMP").get("/api/fraud/holds").andExpect {
            status { isOk() }
            jsonPath("$.items[0].amount") { value("2500.00") }
            jsonPath("$.items[0].source_account_ref") { doesNotExist() }
            jsonPath("$.allowed_actions[0]") { value("decide_hold") }
        }
    }

    @Test
    fun `FD-04 FD-05 a case with its timeline, parties masked for an auditor, evidence by reference only`() {
        gateway.answer("/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, case)
        signIn("u_fra_fd04", "FRA").get("/api/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D").andExpect {
            status { isOk() }
            jsonPath("$.parties.fpids[0]") { value("fp_01JF8Q2K9D4X7M5N3P2R6S8T0A") }
            jsonPath("$.parties.accounts") { doesNotExist() }
            jsonPath("$.entries[0].text") { value("customer called") }
            jsonPath("$.entries[1].evidence.reference") { value("dms://1") }
            jsonPath("$.entries[1].evidence.content") { doesNotExist() }
            jsonPath("$.allowed_actions") {
                value(org.hamcrest.Matchers.hasItems("add_case_entry", "close_case_as_fraud", "refer_case_to_compliance"))
            }
            jsonPath("$.allowed_actions") { value(org.hamcrest.Matchers.not(org.hamcrest.Matchers.hasItem("reopen_case"))) }
        }
        gateway.answer("/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, case)
        signIn("u_aud_fd04", "AUD").get("/api/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D").andExpect {
            status { isOk() }
            jsonPath("$.parties.fpids[0]") { value("fp_…T0A") }
            jsonPath("$.parties.merchant_ids[0]") { value("M-12345") }
            jsonPath("$.entries[0].text") { doesNotExist() }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        // A closed case offers the reopen, to a fraud manager only.
        gateway.answer("/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, case.replace("\"OPEN\"", "\"CLOSED\""))
        signIn("u_frm_fd04", "FRM").get("/api/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D").andExpect {
            jsonPath("$.allowed_actions[0]") { value("reopen_case") }
        }

        gateway.answer("/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D/entries", 201, case)
        signIn("u_fra_fd05", "FRA").post(
            "/api/actions",
            """{"action":"add_case_entry","target":"fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"kind":"task"},"reason":"ask for the CCTV"}""",
        ).andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals("""{"kind":"task","text":"ask for the CCTV"}""", gateway.calls.last().body)
    }

    @Test
    fun `FD-06 closing a case waits for FRM or CMP, and the checker is signed into the call`() {
        val fra = signIn("u_fra_fd06", "FRA")
        val id = JSONObjectUtils.parse(
            fra.post(
                "/api/actions",
                """{"action":"close_case_as_fraud","target":"fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D","params":{"closure_reason":"FF-09"},
                   "reason":"customer confirmed the takeover"}""",
            ).andExpect { jsonPath("$.status") { value("PENDING") } }.andReturn().response.contentAsString,
        )["id"] as String
        assertTrue(gateway.calls.none { it.path.contains("/fraud/cases") }, "nothing is sent before approval")
        signIn("u_fra_fd06b", "FRA").post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        gateway.answer("/fraud/cases/fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D", 200, case.replace("\"OPEN\"", "\"CONFIRMED_FRAUD\""))
        signIn("u_cmp_fd06", "CMP").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        val call = gateway.calls.last()
        assertEquals("""{"status":"CONFIRMED_FRAUD","closure_reason":"FF-09","note":"customer confirmed the takeover"}""", call.body)
        assertTrue(call.headers.keys.any { it.equals("X-FacePal-Checker", ignoreCase = true) })

        signIn("u_fra_fd06c", "FRA").post(
            "/api/actions",
            """{"action":"reopen_case","target":"fcs_01JF8Q2K9D4X7M5N3P2R6S8T0D","reason":"new evidence"}""",
        ).andExpect { status { isForbidden() } }
    }

    @Test
    fun `FD-07 FD-08 FD-09 watchlists, rules and statistics`() {
        val lists =
            """{"entries":[{"kind":"device","value":"dev_01JF8Q2K9D4X7M5N3P2R6S8T0B","reason":"stolen","added_by":"u_fra_1"},
               {"kind":"merchant","value":"M-77777"}],"devices":["dev_01JF8Q2K9D4X7M5N3P2R6S8T0B"]}"""
        gateway.answer("/fraud/watchlists", 200, lists)
        signIn("u_fra_fd07", "FRA").get("/api/fraud/watchlists").andExpect {
            jsonPath("$.entries[0].value") { value("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B") }
            jsonPath("$.devices") { doesNotExist() }
            jsonPath("$.allowed_actions[0]") { value("update_watchlists") }
        }
        gateway.answer("/fraud/watchlists", 200, lists)
        signIn("u_aud_fd07", "AUD").get("/api/fraud/watchlists").andExpect {
            jsonPath("$.entries[0].value") { value("dev_…T0B") }
            jsonPath("$.entries[1].value") { value("M-77777") }
            jsonPath("$.masked") { value(true) }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        // ADR-0079: an account reference becomes its fingerprint before it is stored or sent.
        gateway.answer("/fraud/watchlists", 200, lists)
        val account = signIn("u_fra_fd07b", "FRA").post(
            "/api/actions",
            """{"action":"update_watchlists","target":"watchlists","params":{"entries":[{"kind":"account","value":"acct_tok_9f2c1e"}]},
               "reason":"mule account"}""",
        ).andExpect { jsonPath("$.status") { value("DONE") } }.andReturn().response.contentAsString
        assertFalse("acct_tok_9f2c1e" in account + gateway.calls.last().body)
        assertTrue(Regex("\"value\":\"acf_[0-9a-f]{40}\"").containsMatchIn(gateway.calls.last().body!!), gateway.calls.last().body)

        gateway.answer(
            "/fraud/rules",
            200,
            """{"items":[{"id":"rules.velocity_points","description":"Points","value":"20","unit":"points","level":"bank",
               "stricter":"higher","facepal_limit":"20","threshold":20}],"next_cursor":null}""",
        )
        signIn("u_fra_fd08", "FRA").get("/api/fraud/rules").andExpect {
            jsonPath("$.items[0].value") { value("20") }
            jsonPath("$.items[0].threshold") { doesNotExist() }
            jsonPath("$.allowed_actions[0]") { value("propose_rule_change") }
        }
        signIn("u_fra_fd08b", "FRA").post(
            "/api/actions",
            """{"action":"propose_rule_change","target":"rules.velocity_points","params":{"proposed_value":"35"},"reason":"card testing"}""",
        ).andExpect { jsonPath("$.status") { value("PENDING") } }

        gateway.answer(
            "/fraud/stats",
            200,
            """{"from":"2026-11-12T00:00:00Z","to":"2026-12-12T00:00:00Z","total":3,"by_type":{"RISK_HIGH":2,"RISK_CRITICAL":1},
               "by_priority":{"P1":1,"P2":2},"open":1,"closed_fraud":1,"closed_genuine":1,
               "value_saved":[{"currency":"ILS","amount":"150.50","payments":["pay_1"]}],"median_minutes_to_close":42,"breached":0}""",
        )
        signIn("u_frm_fd09", "FRM").get("/api/fraud/stats?from=2026-11-12T00:00:00Z&q=x").andExpect {
            jsonPath("$.value_saved[0].amount") { value("150.50") }
            jsonPath("$.value_saved[0].payments") { doesNotExist() }
            jsonPath("$.by_type.RISK_HIGH") { value(2) }
            jsonPath("$.median_minutes_to_close") { value(42) }
        }
        assertEquals("from=2026-11-12T00%3A00%3A00Z", gateway.calls.last().query)
    }
}
