package example.facepal.dashboardbff

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The Merchants module's reads and actions (ADR-0044), named by BRD ME IDs. */
class MerchantsReadTest : BffTest() {
    private val mapper = ObjectMapper()

    private fun merchant(id: String = "mer_001", status: String = "ACTIVE", suspension: String = "") =
        """{"id":"$id","name":"Sandbox Corner Grocery","masked_account":"…0001","category_code":"5411","fee_plan":"standard",
           "status":"$status","onboarded_at":"2026-01-02T08:00:00Z","terminals":2,"iban":"PS87SBKA000000000000000900001",
           "webhook_url":"https://merchant.example/hooks","tenant_id":"sbka"$suspension}"""

    private val detail =
        merchant().removeSuffix("}") +
            ""","payment_counts":{"CREDITED":4,"CANCELLED":1},
               "recent_refunds":[{"refund_id":"rf_1","payment_id":"pay_1","amount":"30.00","currency":"ILS","status":"PENDING",
                 "created_at":"2026-12-10T08:00:00Z","customer_fpid":"fp_secret"}],
               "suspensions":[{"id":"sus_0","merchant_id":"mer_001","reason":"old","created_at":"2026-11-01T08:00:00Z",
                 "created_by":"u_fra_1","approved_by":"u_frm_1","lifted_at":"2026-11-02T08:00:00Z","lifted_by":"u_cmp_1"}]}"""

    private val activity =
        """{"month":"2026-12","generated_at":"2026-12-12T03:00:07Z","items":[
           {"merchant_id":"mer_001","currency":"ILS","payments":2,"payment_value":"137.50","refunds":2,"refund_value":"50.00",
            "fees":"1.38","net":"86.12","refund_rate":"1.0000","risk_level":"high","disputes":1,"dispute_rate":"0.5000"},
           {"merchant_id":"mer_004","currency":"ILS","payments":1,"payment_value":"200.00","refunds":0,"refund_value":"0.00",
            "fees":"1.80","net":"198.20","refund_rate":"0.0000","risk_level":"low","disputes":0,"dispute_rate":"0.0000"},
           {"merchant_id":"mer_009","currency":"ILS","payments":0,"payment_value":"0.00","refunds":1,"refund_value":"5.00",
            "fees":"0.00","net":"-5.00","disputes":2}]}"""

    @Test
    fun `ME-01 the list joins the month's figures from the statement model, with totals that match it`() {
        gateway.answer("/merchants", 200, """{"items":[${merchant()},${merchant("mer_004")}],"next_cursor":"bmV4dA"}""")
        gateway.answer("/merchant-activity", 200, activity)
        signIn("u_ops_me01", "OPS").get("/api/merchants?month=2026-12&q=gro&status=ACTIVE&tenant=sbkb").andExpect {
            status { isOk() }
            jsonPath("$.month") { value("2026-12") }
            jsonPath("$.generated_at") { value("2026-12-12T03:00:07Z") }
            jsonPath("$.activity_available") { value(true) }
            jsonPath("$.items[0].id") { value("mer_001") }
            jsonPath("$.items[0].masked_account") { value("…0001") }
            jsonPath("$.items[0].iban") { doesNotExist() }
            jsonPath("$.items[0].webhook_url") { doesNotExist() }
            jsonPath("$.items[0].activity[0].payment_value") { value("137.50") }
            jsonPath("$.items[0].activity[0].risk_level") { value("high") }
            jsonPath("$.items[0].risk_level") { value("high") }
            jsonPath("$.items[1].risk_level") { value("low") }
            // ME-01: the totals are the whole month's, every merchant of the statement, not this page's.
            jsonPath("$.totals[0].currency") { value("ILS") }
            jsonPath("$.totals[0].payments") { value(3) }
            jsonPath("$.totals[0].payment_value") { value("337.50") }
            jsonPath("$.totals[0].refunds") { value(3) }
            jsonPath("$.totals[0].refund_value") { value("55.00") }
            jsonPath("$.totals[0].fees") { value("3.18") }
            jsonPath("$.totals[0].net") { value("279.32") }
            // ME-02 (ADR-0063): the month's disputes, every merchant's, beside the money.
            jsonPath("$.totals[0].disputes") { value(3) }
            jsonPath("$.next_cursor") { value("bmV4dA") }
        }
        val calls = gateway.calls.takeLast(2)
        assertEquals("status=ACTIVE&q=gro", calls.first { it.path == "/merchants" }.query)
        assertEquals("month=2026-12", calls.first { it.path == "/merchant-activity" }.query)

        signIn("u_ops_me01b", "OPS").get("/api/merchants?month=2026-13").andExpect { status { isBadRequest() } }
        for ((user, role) in listOf("u_adm_me01" to "ADM", "u_eng_me01" to "ENG")) {
            signIn(user, role).get("/api/merchants").andExpect { status { isForbidden() } }
        }
    }

    @Test
    fun `ME-01 without the lakehouse the list still answers, saying the figures are missing`() {
        gateway.answer("/merchants", 200, """{"items":[${merchant()}],"next_cursor":null}""")
        gateway.answer("/merchant-activity", 503, """{"code":"LAKEHOUSE_NOT_CONFIGURED"}""")
        signIn("u_vwr_me01", "VWR").get("/api/merchants").andExpect {
            status { isOk() }
            jsonPath("$.activity_available") { value(false) }
            jsonPath("$.items[0].id") { value("mer_001") }
            jsonPath("$.items[0].activity") { doesNotExist() }
            jsonPath("$.totals.length()") { value(0) }
        }
        val month = gateway.calls.first { it.path == "/merchant-activity" }.query!!
        assertTrue(Regex("^month=[0-9]{4}-[0-9]{2}$").matches(month), month)
    }

    @Test
    fun `ME-02 the detail has the account, plan, counts, refunds, disputes, the month's figures and the bank's alerts on it`() {
        gateway.answer("/merchants/mer_001", 200, detail)
        gateway.answer("/merchant-activity", 200, activity)
        gateway.answer(
            "/fraud/alerts",
            200,
            """{"items":[{"id":"fal_1","type":"RISK_HIGH","priority":"P2","status":"NEW","payment_id":"pay_1","merchant_id":"mer_001",
               "device_id":"dev_01JF8Q2K9D4X7M5N3P2R6S8T0B","fpid":"fp_secret","created_at":"2026-12-12T08:00:00Z"}],"next_cursor":null}""",
        )
        signIn("u_fra_me02", "FRA").get("/api/merchants/mer_001?month=2026-12").andExpect {
            status { isOk() }
            jsonPath("$.category_code") { value("5411") }
            jsonPath("$.fee_plan") { value("standard") }
            jsonPath("$.onboarded_at") { value("2026-01-02T08:00:00Z") }
            jsonPath("$.iban") { doesNotExist() }
            jsonPath("$.payment_counts.CREDITED") { value(4) }
            jsonPath("$.recent_refunds[0].amount") { value("30.00") }
            jsonPath("$.recent_refunds[0].customer_fpid") { doesNotExist() }
            jsonPath("$.suspensions[0].lifted_by") { value("u_cmp_1") }
            jsonPath("$.activity[0].net") { value("86.12") }
            jsonPath("$.activity[0].disputes") { value(1) }
            jsonPath("$.activity[0].dispute_rate") { value("0.5000") }
            jsonPath("$.risk_level") { value("high") }
            jsonPath("$.fraud_alerts[0].id") { value("fal_1") }
            jsonPath("$.fraud_alerts[0].fpid") { doesNotExist() }
            jsonPath("$.allowed_actions[0]") { value("suspend_merchant") }
            jsonPath("$.allowed_actions.length()") { value(1) }
        }
        assertEquals("merchant_id=mer_001&limit=20", gateway.calls.first { it.path == "/fraud/alerts" }.query)

        // Without fraud scores no alert is asked for; without merchant.suspend nothing is offered.
        gateway.answer("/merchants/mer_001", 200, detail)
        val before = gateway.calls.size
        signIn("u_ops_me02", "OPS").get("/api/merchants/mer_001").andExpect {
            status { isOk() }
            jsonPath("$.fraud_alerts") { doesNotExist() }
            jsonPath("$.allowed_actions.length()") { value(0) }
        }
        assertFalse(gateway.calls.drop(before).any { it.path == "/fraud/alerts" })
        signIn("u_ops_me02b", "OPS").get("/api/merchants/..%2Fpayments").andExpect { status { is4xxClientError() } }
    }

    @Test
    fun `ME-02 the merchant's payments pass only the allowed filters and fields`() {
        gateway.answer(
            "/merchants/mer_001/payments",
            200,
            """{"items":[{"request_id":"rq_1","payment_id":"pay_1","terminal_id":"term_001_01","amount":"87.50","currency":"ILS",
               "status":"CREDITED","created_at":"2026-12-12T08:00:00Z","customer_fpid":"fp_secret"}],"next_cursor":null}""",
        )
        signIn(
            "u_aud_me02",
            "AUD",
        ).get("/api/merchants/mer_001/payments?status=CREDITED&from=2026-12-01T00:00:00Z&evil=1&limit=20").andExpect {
            status { isOk() }
            jsonPath("$.items[0].amount") { value("87.50") }
            jsonPath("$.items[0].customer_fpid") { doesNotExist() }
        }
        assertEquals("status=CREDITED&from=2026-12-01T00%3A00%3A00Z&limit=20", gateway.calls.last().query)
    }

    @Test
    fun `ME-03 a suspended merchant offers reinstatement, which FRM approves and the gateway receives as a DELETE`() {
        val active =
            ""","suspension":{"id":"sus_01JF8Q2K9D4X7M5N3P2R6S8T0D","merchant_id":"mer_001","reason":"x",
               "created_at":"2026-12-12T08:00:00Z"}"""
        gateway.answer("/merchants/mer_001", 200, merchant(status = "SUSPENDED", suspension = active))
        signIn("u_cmp_me03", "CMP").get("/api/merchants/mer_001").andExpect {
            jsonPath("$.suspension.id") { value("sus_01JF8Q2K9D4X7M5N3P2R6S8T0D") }
            jsonPath("$.allowed_actions[0]") { value("reinstate_merchant") }
            jsonPath("$.allowed_actions.length()") { value(1) }
        }
        gateway.answer("/merchants/mer_001", 200, merchant(status = "SUSPENDED", suspension = active))
        signIn("u_frm_me03", "FRM").get("/api/merchants/mer_001").andExpect { jsonPath("$.allowed_actions.length()") { value(0) } }

        val id = mapper.readTree(
            signIn("u_cmp_me03b", "CMP").post(
                "/api/actions",
                """{"action":"reinstate_merchant","target":"mer_001","params":{"suspension_id":"sus_01JF8Q2K9D4X7M5N3P2R6S8T0D"},
                   "reason":"refunds explained by a product recall"}""",
            ).andExpect { jsonPath("$.status") { value("PENDING") } }.andReturn().response.contentAsString,
        )["id"].asText()
        assertTrue(gateway.calls.none { it.path.contains("/suspensions") }, "nothing is sent before approval")
        gateway.answer("/merchants/mer_001/suspensions/sus_01JF8Q2K9D4X7M5N3P2R6S8T0D", 204, "")
        signIn("u_frm_me03b", "FRM").post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        val call = gateway.calls.last()
        assertEquals("DELETE", call.method)
        assertEquals("/merchants/mer_001/suspensions/sus_01JF8Q2K9D4X7M5N3P2R6S8T0D", call.path)
        assertTrue(call.headers.keys.any { it.equals("X-FacePal-Checker", ignoreCase = true) })
    }
}
