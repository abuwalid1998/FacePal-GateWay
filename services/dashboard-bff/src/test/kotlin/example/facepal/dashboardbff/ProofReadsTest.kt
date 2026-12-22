package example.facepal.dashboardbff

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.support.BffTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.ResultActionsDsl

/** The message trail (TX-05, ADR-0075) and the signature evidence (TX-06, ADR-0076). */
class ProofReadsTest : BffTest() {
    @Autowired lateinit var audit: AuditLog

    private fun json(r: ResultActionsDsl): JsonNode = ObjectMapper().readTree(r.andReturn().response.contentAsByteArray)

    private val trail =
        """{"items":[{"type":"pacs.008","direction":"sent","timestamp":"2026-12-09T10:00:00Z","smuggled":"x",
           "raw_xml":"<Document>\r\n\t<Nm>Rana Customer</Nm></Document>",
           "formatted":{"Document":{"Hdr":{"MsgId":"BK1"},"Tx":{"IntrBkSttlmAmt":{"@Ccy":"ILS","value":"87.50"},
             "Dbtr":{"Nm":"Rana Customer"},"DbtrAcct":{"Id":{"IBAN":"PS92SBKB000000000000000000101"}},"Extra":["note","two"]}}}}]}"""

    private val evidence =
        """{"key_id":"key-dev-12345","device_id":"dev_01JF8Q2K9D4X7M5N3P2R6S8T0B","signature_valid":false,"differs":["amount"],
               "attestation":"passed","liveness_evidence_sha256":"abc","checked_at":"2026-12-09T10:00:00Z","nonce":"secret-nonce",
               "challenge":{"amount":"17.50","currency":"ILS","signed_at":"2026-12-09T09:59:00Z","nonce":"secret-nonce",
                            "source_account_ref":"acct_tok_A1"}}"""

    @Test
    fun `TX-05 an operator reads the bank's XML unchanged, and the view is audited as unmasked`() {
        gateway.answer("/payments/pay_1/messages", 200, trail)
        val body = json(signIn("u_ops_tx05", "OPS").get("/api/payments/pay_1/messages").andExpect { status { isOk() } })
        assertEquals("<Document>\r\n\t<Nm>Rana Customer</Nm></Document>", body.at("/items/0/raw_xml").asText())
        assertEquals("Rana Customer", body.at("/items/0/formatted/Document/Tx/Dbtr/Nm").asText())
        assertTrue(body.at("/items/0/smuggled").isMissingNode)
        val entry = audit.recent("sbka", 5).first { it.userId == "u_ops_tx05" }
        assertEquals("payment.messages" to true, entry.event to entry.unmasked)
    }

    @Test
    fun `TX-05 a role without customer data sees the technical fields only`() {
        gateway.answer("/payments/pay_1/messages", 200, trail)
        val r = signIn("u_eng_tx05", "ENG").get("/api/payments/pay_1/messages").andExpect { status { isOk() } }
        val text = r.andReturn().response.getContentAsString(Charsets.UTF_8)
        assertFalse("Rana" in text || "PS92" in text || "note" in text || "raw_xml" in text, text)
        val body = json(r)
        assertEquals("BK1", body.at("/items/0/formatted/Document/Hdr/MsgId").asText())
        assertEquals("87.50", body.at("/items/0/formatted/Document/Tx/IntrBkSttlmAmt/value").asText())
        assertEquals("…", body.at("/items/0/formatted/Document/Tx/DbtrAcct/Id/IBAN").asText())
        assertTrue(body["masked"].asBoolean())
        assertFalse(audit.recent("sbka", 5).first { it.userId == "u_eng_tx05" }.unmasked)
        signIn("u_exe_tx05", "EXE").get("/api/payments/pay_1/messages").andExpect { status { isForbidden() } }
    }

    @Test
    fun `TX-05 a bank that does not list or does not answer is said to be so`() {
        val ops = signIn("u_ops_tx05b", "OPS")
        gateway.answer("/payments/pay_1/messages", 501, """{"code":"MESSAGES_NOT_OFFERED"}""")
        ops.get("/api/payments/pay_1/messages").andExpect {
            status { isNotImplemented() }
            jsonPath("$.code") { value("MESSAGES_NOT_OFFERED") }
        }
        gateway.answer("/payments/pay_1/messages", 503, """{"code":"BANK_UNAVAILABLE"}""")
        ops.get("/api/payments/pay_1/messages").andExpect { jsonPath("$.code") { value("BANK_UNAVAILABLE") } }
        gateway.answer("/payments/pay_1/messages", 503, """{"code":"SOMETHING_ELSE"}""")
        ops.get("/api/payments/pay_1/messages").andExpect { jsonPath("$.code") { value("GATEWAY_UNAVAILABLE") } }
    }

    @Test
    fun `TX-06 the evidence never shows a nonce or an account, and hides the device from a masked role`() {
        gateway.answer("/payments/pay_1/evidence", 200, evidence)
        val r = signIn("u_ops_tx06", "OPS").get("/api/payments/pay_1/evidence").andExpect { status { isOk() } }
        val text = r.andReturn().response.getContentAsString(Charsets.UTF_8)
        assertFalse("secret-nonce" in text || "acct_tok" in text, text)
        val body = json(r)
        assertFalse(body["signature_valid"].asBoolean())
        assertEquals("amount", body.at("/differs/0").asText())
        assertEquals("17.50", body.at("/challenge/amount").asText())
        assertEquals("dev_01JF8Q2K9D4X7M5N3P2R6S8T0B", body["device_id"].asText())
        assertEquals("payment.evidence", audit.recent("sbka", 5).first { it.userId == "u_ops_tx06" }.event)
        gateway.answer("/payments/pay_1/evidence", 200, evidence)
        signIn("u_vwr_tx06", "VWR").get("/api/payments/pay_1/evidence").andExpect { jsonPath("$.device_id") { value("dev_…T0B") } }
        signIn("u_eng_tx06", "ENG").get("/api/payments/pay_1/evidence").andExpect { status { isForbidden() } }
    }
}
