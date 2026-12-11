package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status

/** LM-01: the live monitor's stream, relayed from gateway-v1 streamEvents with an allow-list of fields. */
class EventsTest : BffTest() {
    private val upstream =
        """
        retry: 1000

        id: evt_1
        event: payment.submitted.to.bank
        data: {"id":"evt_1","occurred_at":1799913600123,"tenant_id":"sbka","traceparent":"00-abc-def-01","type":"PAYMENT_SUBMITTED_TO_BANK","payment_id":"pay_01JHX4C2Q8","end_to_end_id":"E2E1","station":"bank","amount":"87.50","currency":"ILS","status":"SUBMITTED","merchant_id":"mer_001","terminal_id":"term_1","request_id":"rq_1"}

        : keep-alive

        id: evt_2
        event: payment.declined
        data: {"id":"evt_2","occurred_at":1799913601000,"type":"PAYMENT_DECLINED","payment_id":"pay_01JHX4BZ7T","station":"risk","amount":"5.00","currency":"ILS","status":"DECLINED","reason_code":"RISK_CRITICAL"}

        event: reset
        data: {}

        """.trimIndent() + "\n\n"

    @Test
    fun `LM-01 events are relayed with only the fields the live view needs, resuming from Last-Event-ID`() {
        gateway.answer("/events/stream", 200, upstream)
        val ops = signIn("u_ops_lm01", "OPS")
        val c = ops.cookie
        val started =
            mvc.get("/api/events") {
                cookie(c)
                header("Last-Event-ID", "evt_0")
            }.andExpect { request { asyncStarted() } }.andReturn()
        val body = mvc.perform(asyncDispatch(started)).andExpect(status().isOk).andReturn().response.contentAsString

        assertTrue(body.contains("id: evt_1\ndata: {\"id\":\"evt_1\",\"type\":\"payment.submitted.to.bank\""), body)
        assertTrue(body.contains("\"occurred_at\":\"2027-01-14T08:00:00.123Z\""), "times become ISO 8601")
        assertTrue(body.contains("\"station\":\"bank\""))
        assertTrue(body.contains("\"reason_code\":\"RISK_CRITICAL\""))
        assertTrue(body.contains("event: reset\ndata: {}"))
        for (secret in listOf("traceparent", "terminal_id", "request_id", "end_to_end_id", "tenant_id")) {
            assertFalse(body.contains(secret), "$secret is not relayed")
        }
        val call = gateway.calls.single()
        assertEquals("/events/stream", call.path)
        assertEquals("evt_0", call.headers["last-event-id"])
        assertEquals(null, call.headers["x-facepal-actor"])
    }

    @Test
    fun `CM-03 a role without the live monitor gets Not permitted, and the gateway is never asked`() {
        signIn("u_csa_lm", "CSA").get("/api/events").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("NOT_PERMITTED") }
        }
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun `a gateway that does not stream is a clear 502`() {
        gateway.answer("/events/stream", 503, """{"code":"UNAVAILABLE"}""")
        signIn("u_ops_lm502", "OPS").get("/api/events").andExpect {
            status { isBadGateway() }
            jsonPath("$.code") { value("GATEWAY_UNAVAILABLE") }
        }
    }
}
