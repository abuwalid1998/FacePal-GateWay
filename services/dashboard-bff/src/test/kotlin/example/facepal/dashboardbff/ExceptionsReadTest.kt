package example.facepal.dashboardbff

import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The exceptions queue (BRD RS-02, RS-03; ADR-0028) as the BFF serves it to the dashboard. */
class ExceptionsReadTest : BffTest() {
    private val page =
        """{"items":[
             {"id":"ex_1","type":"EX-07","payment_id":"pay_1","status":"OPEN","due_at":"2027-01-11T09:00:00Z","amount":"87.50",
              "currency":"ILS","payment_status":"CREDITED","history":[{"at":"2027-01-11T08:00:00Z","after_status":"OPEN","trace":"x"}],
              "smuggled":"anything"},
             {"id":"ex_2","type":"EX-02","payment_id":"pay_2","status":"IN_PROGRESS","due_at":"2027-01-11T08:30:00Z"}
           ],"next_cursor":"c1"}"""

    @Suppress("UNCHECKED_CAST")
    private fun allowed(json: String, index: Int): List<String> {
        val body = com.fasterxml.jackson.databind.ObjectMapper().readValue(json, Map::class.java)
        return ((body["items"] as List<Map<String, Any?>>)[index]["allowed_actions"] as List<String>)
    }

    @Test
    fun `RS-02 the queue passes only known filters and keeps only known fields`() {
        gateway.answer("/exceptions", 200, page)
        signIn("u_ops_rs02", "OPS").get("/api/exceptions?status=OPEN,IN_PROGRESS&type=EX-07&evil=1&limit=20").andExpect {
            status { isOk() }
            jsonPath("$.items[0].id") { value("ex_1") }
            jsonPath("$.items[0].amount") { value("87.50") }
            jsonPath("$.items[0].smuggled") { doesNotExist() }
            jsonPath("$.items[0].history[0].after_status") { value("OPEN") }
            jsonPath("$.items[0].history[0].trace") { doesNotExist() }
            jsonPath("$.next_cursor") { value("c1") }
        }
        assertEquals("status=OPEN%2CIN_PROGRESS&type=EX-07&limit=20", gateway.calls.single().query)
    }

    @Test
    fun `RS-03 each exception shows only the fixes its type allows that the role may start`() {
        repeat(3) { gateway.answer("/exceptions", 200, page) }
        val ops = signIn("u_ops_rs03", "OPS").get("/api/exceptions").andReturn().response.contentAsString
        assertEquals(listOf("match_reconciliation", "update_exception"), allowed(ops, 0), "OPS makes a match, never a write-off")
        assertEquals(listOf("retry_technical_reject", "update_exception"), allowed(ops, 1))

        val sup = signIn("u_sup_rs03", "SUP").get("/api/exceptions").andReturn().response.contentAsString
        assertEquals(listOf("update_exception", "write_off_exception"), allowed(sup, 0), "SUP checks a match; it does not make one")

        val fra = signIn("u_fra_rs03", "FRA").get("/api/exceptions").andReturn().response.contentAsString
        assertTrue(allowed(fra, 0).isEmpty(), "fraud analysts see the queue but fix nothing here")
    }

    @Test
    fun `EX-10 offers no retry, because the bank confirmed the cancellation and the till was told it was declined`() {
        gateway.answer(
            "/exceptions",
            200,
            """{"items":[{"id":"ex_10","type":"EX-10","payment_id":"pay_10","status":"OPEN","payment_status":"DECLINED"},
                         {"id":"ex_2","type":"EX-02","payment_id":"pay_2","status":"OPEN","payment_status":"REJECTED"}]}""",
        )
        val ops = signIn("u_ops_ex10", "OPS").get("/api/exceptions").andReturn().response.contentAsString
        assertEquals(listOf("update_exception"), allowed(ops, 0), "ADR-0049: the customer pays again at the till")
        assertEquals(listOf("retry_technical_reject", "update_exception"), allowed(ops, 1), "EX-02 keeps its retry")
    }

    @Test
    fun `EX-08 a dispute is kept member by member, and resolving it is offered with recall and refund`() {
        gateway.answer(
            "/exceptions",
            200,
            """{"items":[{"id":"ex_8","type":"EX-08","payment_id":"pay_8","status":"OPEN","payment_status":"CREDITED",
                          "dispute":{"kind":"unauthorised","channel":"call_centre","scheme_reference":"CB-1","smuggled":"x"}},
                         {"id":"ex_9","type":"EX-07","payment_id":"pay_9","status":"OPEN","dispute":"not an object"}]}""",
        )
        val ops = signIn("u_ops_ex08r", "OPS").get("/api/exceptions").andExpect {
            jsonPath("$.items[0].dispute.kind") { value("unauthorised") }
            jsonPath("$.items[0].dispute.scheme_reference") { value("CB-1") }
            jsonPath("$.items[0].dispute.smuggled") { doesNotExist() }
            jsonPath("$.items[1].dispute") { doesNotExist() }
        }.andReturn().response.contentAsString
        assertEquals(listOf("request_recall", "request_refund", "update_exception"), allowed(ops, 0))
    }

    @Test
    fun `CM-03 roles without the Exceptions module are refused before the gateway is asked`() {
        for ((user, role) in listOf("u_csa_ex" to "CSA", "u_eng_ex" to "ENG", "u_exe_ex" to "EXE")) {
            signIn(user, role).get("/api/exceptions").andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("NOT_PERMITTED") }
            }
        }
        assertTrue(gateway.calls.isEmpty())
    }
}
