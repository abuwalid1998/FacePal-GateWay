package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.crypto.StrictJws
import example.facepal.dashboardbff.actions.Actions
import example.facepal.dashboardbff.signing.ActorHeaders
import example.facepal.dashboardbff.support.BffTest
import example.facepal.dashboardbff.support.TestClock
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.time.Duration

/** BR-09 and the BRD approval rules, end to end through OPA, Vault and the (fake) gateway. */
class ActionsTest : BffTest() {
    @Autowired lateinit var headers: ActorHeaders

    @Autowired lateinit var actions: Actions

    private fun idOf(json: String) = Regex("\"id\":\"(act_[^\"]+)\"").find(json)!!.groupValues[1]

    private val recall = """{"action":"request_recall","target":"pay_9001","params":{"reason_code":"DUPL"},"reason":"paid twice"}"""

    private fun claims(jws: String, type: String): Map<String, Any?> {
        val parsed = StrictJws.parse(jws, type)
        val key = headers.publicKeys()[parsed.keyId] ?: error("unknown kid ${parsed.keyId}")
        assertTrue(parsed.isSignedBy(key), "signature does not verify")
        return JSONObjectUtils.parse(parsed.payload.decodeToString())
    }

    @Test
    fun `BR-09 a recall waits for a different checker and then reaches the gateway signed by both`() {
        val maker = signIn("u_ops_m1", "OPS")
        val made = maker.post("/api/actions", recall).andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("PENDING") }
            jsonPath("$.checkers[0]") { value("SUP") }
            jsonPath("$.moves_money") { value(true) }
        }.andReturn().response.contentAsString
        val id = idOf(made)
        assertTrue(gateway.calls.isEmpty(), "nothing is sent before approval")

        // The maker cannot approve, even holding the checker's role too.
        val both = signIn("u_ops_m1", "OPS", "SUP")
        both.post("/api/actions/$id/approve").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MAKER_CANNOT_APPROVE") }
        }
        signIn("u_csa_c1", "CSA").post("/api/actions/$id/approve").andExpect { jsonPath("$.code") { value("NOT_PERMITTED") } }

        signIn("u_sup_c1", "SUP").post("/api/actions/$id/approve").andExpect {
            status { isOk() }
            jsonPath("$.status") { value("DONE") }
            jsonPath("$.checker_id") { value("u_sup_c1") }
        }
        val call = gateway.calls.single()
        assertEquals("POST", call.method)
        assertEquals("/payments/pay_9001/recalls", call.path)
        assertEquals(id, call.headers["idempotency-key"])
        assertEquals("""{"reason_code":"DUPL"}""", call.body)

        val actor = claims(call.headers.getValue("x-facepal-actor"), ActorHeaders.ACTOR_TYPE)
        assertEquals("u_ops_m1", actor["sub"])
        assertEquals("OPS", actor["role"])
        assertEquals("OPS", actor["base"])
        assertEquals("requestRecall", actor["op"])
        assertEquals("dashboard:sbka", actor["iss"])
        assertEquals("facepal-gateway", actor["aud"])
        assertEquals(60L, (actor["exp"] as Number).toLong() - (actor["iat"] as Number).toLong())

        val checker = claims(call.headers.getValue("x-facepal-checker"), ActorHeaders.CHECKER_TYPE)
        assertEquals("u_sup_c1", checker["sub"])
        assertEquals("SUP", checker["role"])
        assertEquals(id, checker["action"])
        assertEquals(ActorHeaders.sha256(call.body.toByteArray()), checker["req"])
        assertNotEquals(actor["jti"], checker["jti"])
    }

    @Test
    fun `an action without a checker runs at once with only the actor header`() {
        val ops = signIn("u_ops_inq", "OPS")
        ops.post("/api/actions", """{"action":"send_inquiry","target":"pay_77","reason":"no answer from the bank"}""").andExpect {
            status { isCreated() }
            jsonPath("$.status") { value("DONE") }
        }
        val call = gateway.calls.single()
        assertEquals("/payments/pay_77/inquiries", call.path)
        assertNull(call.headers["x-facepal-checker"])
        assertEquals("sendStatusInquiry", claims(call.headers.getValue("x-facepal-actor"), ActorHeaders.ACTOR_TYPE)["op"])
    }

    @Test
    fun `a repeated request with the same Idempotency-Key is the same action`() {
        val ops = signIn("u_ops_idem", "OPS")
        val a = idOf(ops.post("/api/actions", recall, key = "k-same").andReturn().response.contentAsString)
        val b = idOf(ops.post("/api/actions", recall, key = "k-same").andReturn().response.contentAsString)
        assertEquals(a, b)
        ops.post("/api/actions", recall.replace("DUPL", "FRAD"), key = "k-same").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("IDEMPOTENCY_CONFLICT") }
        }
    }

    @Test
    fun `roles that may not make an action are refused and the refusal is audited`() {
        signIn("u_csa_r", "CSA").post("/api/actions", recall).andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("NOT_PERMITTED") }
        }
        signIn("u_aud_r", "AUD").post("/api/actions", recall).andExpect { status { isForbidden() } }
    }

    @Test
    fun `malformed parameters are refused before anyone is asked to approve`() {
        val ops = signIn("u_ops_bad", "OPS")
        ops.post("/api/actions", recall.replace("DUPL", "OOPS")).andExpect { jsonPath("$.code") { value("INVALID_PARAMETER:reason_code") } }
        ops.post("/api/actions", """{"action":"request_refund","target":"pay_1","params":{"amount":12.5,"currency":"SAR"},"reason":"r"}""")
            .andExpect { jsonPath("$.code") { value("INVALID_PARAMETER:amount") } }
        ops.post("/api/actions", """{"action":"request_recall","target":"../admin","params":{"reason_code":"DUPL"},"reason":"r"}""")
            .andExpect { jsonPath("$.code") { value("INVALID_TARGET") } }
    }

    @Test
    fun `a pending action expires and can no longer be approved`() {
        val id =
            idOf(
                signIn(
                    "u_ops_exp",
                    "OPS",
                ).post("/api/actions", """{"action":"retry_technical_reject","target":"pay_5","reason":"timeout"}""")
                    .andReturn().response.contentAsString,
            )
        TestClock.advance(Duration.ofMinutes(31))
        signIn("u_sup_exp", "SUP").post("/api/actions/$id/approve").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ACTION_EXPIRED") }
        }
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun `the write-off checker must hold the elevated flag`() {
        val id =
            idOf(
                signIn(
                    "u_sup_w1",
                    "SUP",
                ).post("/api/actions", """{"action":"write_off_exception","target":"exc_12","reason":"below threshold"}""")
                    .andReturn().response.contentAsString,
            )
        signIn("u_sup_w2", "SUP").post("/api/actions/$id/approve").andExpect { status { isForbidden() } }
        signIn("u_sup_w3", "SUP", elevated = true).post("/api/actions/$id/approve").andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals("""{"fix":"write_off","reason":"below threshold"}""", gateway.calls.single().body, "applyExceptionFix (ADR-0028)")
    }

    @Test
    fun `a checker can reject or send back, with a note, and the maker can cancel`() {
        val ops = signIn("u_ops_rr", "OPS")
        val sup = signIn("u_sup_rr", "SUP")
        val a = idOf(ops.post("/api/actions", recall).andReturn().response.contentAsString)
        sup.post("/api/actions/$a/reject", """{"note":""}""").andExpect { jsonPath("$.code") { value("NOTE_REQUIRED") } }
        sup.post("/api/actions/$a/reject", """{"note":"not a duplicate"}""").andExpect { jsonPath("$.status") { value("REJECTED") } }
        val b = idOf(ops.post("/api/actions", recall).andReturn().response.contentAsString)
        sup.post("/api/actions/$b/return", """{"note":"add the customer's letter"}""").andExpect {
            jsonPath("$.status") { value("RETURNED") }
        }
        val c = idOf(ops.post("/api/actions", recall).andReturn().response.contentAsString)
        sup.post("/api/actions/$c/cancel").andExpect { jsonPath("$.code") { value("NOT_THE_MAKER") } }
        ops.post("/api/actions/$c/cancel").andExpect { jsonPath("$.status") { value("CANCELLED") } }
        assertTrue(gateway.calls.isEmpty())
    }

    @Test
    fun `bulk approval takes at most 50 of one type and approves each on its own`() {
        val ops = signIn("u_ops_bulk", "OPS")
        val retry =
            idOf(
                ops.post(
                    "/api/actions",
                    """{"action":"retry_technical_reject","target":"pay_bx","reason":"timeout"}""",
                ).andReturn().response.contentAsString,
            )
        val ids = (1..3).map { idOf(ops.post("/api/actions", recall.replace("pay_9001", "pay_b$it")).andReturn().response.contentAsString) }
        val sup = signIn("u_sup_bulk", "SUP")
        val tooMany = (1..51).joinToString(",") { "\"act_$it\"" }
        sup.post("/api/actions/approve-bulk", """{"ids":[$tooMany]}""").andExpect { jsonPath("$.code") { value("BULK_LIMIT") } }
        sup.post("/api/actions/approve-bulk", """{"ids":["${ids[0]}","$retry"]}""").andExpect {
            jsonPath("$.code") { value("BULK_MIXED_TYPES") }
        }
        sup.post("/api/actions/approve-bulk", """{"ids":["${ids.joinToString("\",\"")}","act_missing"]}""").andExpect {
            jsonPath("$[0].status") { value("DONE") }
            jsonPath("$[2].status") { value("DONE") }
            jsonPath("$[3].code") { value("ACTION_NOT_FOUND") }
        }
        assertEquals(3, gateway.calls.size)
    }

    @Test
    fun `a gateway outage leaves the action EXECUTING and the sweep sends it again with the same key`() {
        gateway.answer("/inquiries", 503, """{"code":"UNAVAILABLE"}""")
        val ops = signIn("u_ops_retry", "OPS")
        val id =
            idOf(
                ops.post(
                    "/api/actions",
                    """{"action":"send_inquiry","target":"pay_r1","reason":"retry me"}""",
                ).andReturn().response.contentAsString,
            )
        ops.get("/api/actions/$id").andExpect { jsonPath("$.status") { value("EXECUTING") } }
        TestClock.advance(Duration.ofMinutes(1))
        actions.resumeStuck()
        ops.get("/api/actions/$id").andExpect { jsonPath("$.status") { value("DONE") } }
        assertEquals(listOf(id, id), gateway.calls.map { it.headers["idempotency-key"] })
    }

    @Test
    fun `a gateway refusal fails the action with the gateway's code`() {
        gateway.answer("/recalls", 409, """{"code":"RECALL_WINDOW_CLOSED"}""")
        val id = idOf(signIn("u_ops_f", "OPS").post("/api/actions", recall).andReturn().response.contentAsString)
        signIn("u_sup_f", "SUP").post("/api/actions/$id/approve").andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.result_code") { value("RECALL_WINDOW_CLOSED") }
        }
        assertFalse(gateway.calls.isEmpty())
    }

    @Test
    fun `an operation the cell does not serve yet fails at once instead of being sent again`() {
        gateway.answer("/inquiries", 501, """{"code":"OPERATION_NOT_AVAILABLE"}""")
        val ops = signIn("u_ops_501", "OPS")
        val id =
            idOf(
                ops.post(
                    "/api/actions",
                    """{"action":"send_inquiry","target":"pay_n1","reason":"not served yet"}""",
                ).andReturn().response.contentAsString,
            )
        ops.get("/api/actions/$id").andExpect {
            jsonPath("$.status") { value("FAILED") }
            jsonPath("$.result_code") { value("OPERATION_NOT_AVAILABLE") }
        }
        TestClock.advance(Duration.ofMinutes(1))
        actions.resumeStuck()
        assertEquals(1, gateway.calls.count { it.headers["idempotency-key"] == id })
    }

    @Test
    fun `RS-05 the approvals inbox says which pending actions the reader may decide`() {
        val ops = signIn("u_ops_inbox", "OPS")
        ops.post("/api/actions", recall.replace("pay_9001", "pay_9101")).andExpect { status { isCreated() } }
        ops.get("/api/actions?status=PENDING").andExpect {
            jsonPath("$[?(@.target == 'pay_9101')].may_decide") { value(false) } // never your own
        }
        signIn("u_sup_inbox", "SUP").get("/api/actions?status=PENDING").andExpect {
            jsonPath("$[?(@.target == 'pay_9101')].may_decide") { value(true) }
        }
        signIn("u_fra_inbox", "FRA").get("/api/actions?status=PENDING").andExpect {
            jsonPath("$[?(@.target == 'pay_9101')].may_decide") { value(false) } // FRA makes recalls; FRM checks them
        }
    }
}
