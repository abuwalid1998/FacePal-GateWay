package example.facepal.dashboardbff

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired

/** The dashboard's reads (ADR-0027): policy first, then the gateway, then the role's masking. */
class ReadsTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    private val summary =
        """{"id":"pay_1","end_to_end_id":"E2E1","status":"CREDITED","amount":"87.50","currency":"ILS","merchant_id":"mer_001",
           "customer_fpid":"fp_01JF8Q2K9D4X7M5N3P2R6S8T0B","masked_account":"••1234","created_at":"2027-01-11T08:00:00Z",
           "smuggled":"anything the gateway adds"}"""

    private fun detail(id: String, extra: String) = summary.replace("pay_1", id).trimEnd().dropLast(1) + extra

    @Test
    fun `TX-01 a search passes only known filters and returns a masked page to a role with a masked view`() {
        gateway.answer("/payments", 200, """{"items":[$summary],"next_cursor":"abc"}""")
        val viewer = signIn("u_vwr_tx01", "VWR")
        val page = viewer.get("/api/payments?q=pay_1&status=CREDITED,FINAL&amount_min=1.00&evil=1&limit=20").andExpect {
            status { isOk() }
            jsonPath("$.items[0].id") { value("pay_1") }
            jsonPath("$.items[0].amount") { value("87.50") }
            jsonPath("$.items[0].customer_fpid") { value("fp_…T0B") }
            jsonPath("$.items[0].smuggled") { doesNotExist() }
            jsonPath("$.next_cursor") { value("abc") }
        }.andReturn().response.contentAsString
        assertFalse(page.contains("fp_01JF8Q2K9D4X7M5N3P2R6S8T0B"))
        val call = gateway.calls.single()
        assertEquals("GET", call.method)
        assertEquals("/payments", call.path)
        assertEquals("q=pay_1&status=CREDITED%2CFINAL&amount_min=1.00&limit=20", call.query, "the allow-listed filters, in order")
        assertTrue(call.headers["x-facepal-actor"] == null, "reads carry no acting user")
    }

    @Test
    fun `RS-06 RS-07 EX-02 the detail carries the recall and retry windows, the recalls and the refunds, member by member`() {
        val extra =
            ""","recall_until":"2027-01-14T08:00:00Z","retry_until":"2027-01-11T08:30:00Z",
               "recalls":[{"id":"rc_1","payment_id":"pay_4","status":"REJECTED","reason_code":"DUPL","answer_code":"CUST",
                           "requested_at":"2027-01-11T09:00:00Z","answered_at":"2027-01-11T10:00:00Z","maker_sub":"u_ops_1"}],
               "refunds":[{"id":"rf_1","payment_id":"pay_4","status":"PENDING","amount":"5.00","currency":"ILS","end_to_end_id":"x"}]}"""
        gateway.answer("/payments/pay_4", 200, detail("pay_4", extra))
        val body = signIn("u_vwr_rs06", "VWR").get("/api/payments/pay_4").andExpect {
            status { isOk() }
            jsonPath("$.recall_until") { value("2027-01-14T08:00:00Z") }
            jsonPath("$.retry_until") { value("2027-01-11T08:30:00Z") }
            jsonPath("$.recalls[0].id") { value("rc_1") }
            jsonPath("$.recalls[0].answer_code") { value("CUST") }
            jsonPath("$.recalls[0].maker_sub") { doesNotExist() }
            jsonPath("$.refunds[0].amount") { value("5.00") }
            jsonPath("$.refunds[0].status") { value("PENDING") }
            jsonPath("$.refunds[0].end_to_end_id") { doesNotExist() }
        }.andReturn().response.contentAsString
        assertFalse(body.contains("u_ops_1"))

        // Anything but a list of objects is dropped, never passed through.
        gateway.answer("/payments/pay_5", 200, detail("pay_5", ""","recalls":"rc_1","refunds":[1,{"id":"rf_2","amount":5.0}]}"""))
        signIn("u_vwr_rs06b", "VWR").get("/api/payments/pay_5").andExpect {
            jsonPath("$.recalls") { isEmpty() }
            jsonPath("$.refunds.length()") { value(1) }
            jsonPath("$.refunds[0].amount") { doesNotExist() }
        }
    }

    @Test
    fun `EX-08 the detail offers to open a dispute on a payment that took the money, to a role that may inquire`() {
        gateway.answer("/payments/pay_6", 200, detail("pay_6", "}").replace("CREDITED", "FINAL"))
        signIn("u_ops_ex08", "OPS").get("/api/payments/pay_6").andExpect {
            status { isOk() }
            jsonPath("$.allowed_actions.length()") { value(1) }
            jsonPath("$.allowed_actions[0]") { value("open_dispute") }
        }
        gateway.answer("/payments/pay_6", 200, detail("pay_6", "}").replace("CREDITED", "FINAL"))
        signIn("u_vwr_ex08", "VWR").get("/api/payments/pay_6").andExpect { jsonPath("$.allowed_actions") { isEmpty() } }
        gateway.answer("/payments/pay_7", 200, detail("pay_7", "}").replace("CREDITED", "SENT"))
        signIn("u_fra_ex08", "FRA").get("/api/payments/pay_7").andExpect { jsonPath("$.allowed_actions") { isEmpty() } }
    }

    @Test
    fun `TX-03 an operator sees the payment unmasked, and the view is audited, but no fraud score`() {
        gateway.answer("/payments/pay_2", 200, detail("pay_2", ""","station":"settled","risk_band":"HIGH"}"""))
        val ops = signIn("u_ops_tx03", "OPS")
        ops.get("/api/payments/pay_2").andExpect {
            status { isOk() }
            jsonPath("$.customer_fpid") { value("fp_01JF8Q2K9D4X7M5N3P2R6S8T0B") }
            jsonPath("$.station") { value("settled") }
            jsonPath("$.risk_band") { doesNotExist() }
            jsonPath("$.masked") { value(false) }
        }
        val entry = audit.recent("sbka", 5).first { it.userId == "u_ops_tx03" }
        assertEquals("payment.view", entry.event)
        assertEquals("pay_2", entry.obj)
        assertTrue(entry.unmasked)

        gateway.answer("/payments/pay_2", 200, detail("pay_2", ""","risk_band":"HIGH"}"""))
        signIn("u_fra_tx03", "FRA").get("/api/payments/pay_2").andExpect { jsonPath("$.risk_band") { value("HIGH") } }
    }

    @Test
    fun `CM-03 a role without the module gets Not permitted and the gateway is never asked`() {
        val engineer = signIn("u_eng_cm03", "ENG")
        engineer.get("/api/payments/pay_1").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("NOT_PERMITTED") }
        }
        engineer.get("/api/payments?q=pay_1").andExpect { status { isForbidden() } }
        assertTrue(gateway.calls.isEmpty())
        engineer.get("/api/payments/pay_1/journey").andExpect { status { isOk() } } // engineers see journeys (BRD matrix)
    }

    @Test
    fun `AN-09 a journey carries stations and times only`() {
        gateway.answer(
            "/payments/pay_3/journey",
            200,
            """{"items":[{"id":"jev_1","type":"approval.signed","occurred_at":"2027-01-11T08:00:00Z","station":"gateway","duration_ms":0,
               "status":"CREATED","trace":"00-abc","iso_message":{"type":"pacs.008"}}],"next_cursor":null}""",
        )
        signIn("u_vwr_an09", "VWR").get("/api/payments/pay_3/journey").andExpect {
            status { isOk() }
            jsonPath("$.items[0].station") { value("gateway") }
            jsonPath("$.items[0].duration_ms") { value(0) }
            jsonPath("$.items[0].trace") { doesNotExist() }
        }
    }

    @Test
    fun `OV-01 stats pass the period and a gateway failure is a clear 502, a missing payment a 404`() {
        gateway.answer("/stats", 200, """{"period":"today","totals":{"count":3,"value":"11.05","currency":"ILS"},"series":[]}""")
        val exec = signIn("u_exe_ov01", "EXE")
        exec.get("/api/stats?period=today&time_zone=Asia/Hebron").andExpect {
            status { isOk() }
            jsonPath("$.totals.value") { value("11.05") }
        }
        assertEquals("period=today&time_zone=Asia%2FHebron", gateway.calls.single().query)

        gateway.answer("/stats", 503, """{"code":"GATEWAY_UNAVAILABLE"}""")
        exec.get("/api/stats").andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("GATEWAY_UNAVAILABLE") }
        }
        gateway.answer("/payments/pay_9", 404, """{"code":"PAYMENT_NOT_FOUND"}""")
        signIn("u_ops_404", "OPS").get("/api/payments/pay_9").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("PAYMENT_NOT_FOUND") }
        }
    }

    @Test
    fun `a path the browser sends cannot reach another gateway path`() {
        signIn("u_ops_path", "OPS").get("/api/payments/..%2Fstats").andExpect { status { isBadRequest() } }
        assertTrue(gateway.calls.isEmpty())
    }
}
