package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankMessage
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.bank.MessagesNotOffered
import example.facepal.transactionengine.gateway.KeptApprovalResult
import example.facepal.transactionengine.gateway.MessageTrail
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.state.State
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.util.UUID

/** The dashboard's money actions the engine serves through gateway-v1 (RS-04, RS-07, ADR-0047). */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class)
class GatewayActionsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val checker: ScriptedChecker,
    @Autowired val clock: TestClock,
    @Autowired val jdbc: org.springframework.jdbc.core.simple.JdbcClient,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_gateway_actions_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @BeforeEach
    fun reset() = bank.reset()

    /** A payment from Sandbox Bank B's customer to a Sandbox Bank A merchant, sent to the bank. */
    private fun sent(amount: String = "87.50", approval: Map<String, Any?>? = null): String {
        clock.advance(Duration.ofMinutes(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
                "approval" to approval,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        assertEquals(State.SENT, payments.load(pay, lock = false)!!.status)
        return pay
    }

    private fun credited(amount: String = "87.50"): String {
        val pay = sent(amount)
        mvc.post("/internal/v1/bank-results") {
            header("Idempotency-Key", "br-$pay")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(mapOf("payment_id" to pay, "status" to "CREDITED", "reason_code" to "ACSC"))
        }.andExpect { status { isNoContent() } }
        return pay
    }

    private fun inquire(
        pay: String,
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
        actor: String? = "u_ops_1",
    ): ResultActionsDsl = mvc.post("/internal/gateway/v1/payments/$pay/inquiries") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        actor?.let { header("X-FacePal-Actor-Sub", it) }
        header("X-FacePal-Actor-Base", "OPS")
    }

    private fun refund(body: Map<String, Any?>, key: String = UUID.randomUUID().toString(), tenant: String = "sbkb"): ResultActionsDsl =
        mvc.post("/internal/gateway/v1/refunds") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
            header("X-FacePal-Actor-Sub", "u_ops_1")
            header("X-FacePal-Actor-Base", "OPS")
            header("X-FacePal-Checker-Sub", "u_sup_1")
            header("X-FacePal-Checker-Base", "SUP")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }

    private fun json(r: ResultActionsDsl): Map<String, Any?> = mapper.readValue(r.andReturn().response.contentAsString)

    @Test
    fun `RS-04 a status inquiry asks the payer's bank and applies its answer like the engine's own`() {
        val pay = sent()
        bank.onInquire = { BankAnswer("CREDITED") }
        val key = UUID.randomUUID().toString()
        val first = json(inquire(pay, key).andExpect { status { isCreated() } })
        assertEquals(pay, first["payment_id"])
        assertEquals("CREDITED", first["result"])
        assertTrue((first["id"] as String).startsWith("inq_"))
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)

        // The same action sent twice: one inquiry at the bank (same key) and the same answer.
        val again = json(inquire(pay, key).andExpect { status { isCreated() } })
        assertEquals(first, again)
        val asked = bank.calls.filter { it.kind == "inquire" && it.paymentId == pay }.map { it.key }.toSet()
        assertEquals(setOf("inq-$pay-m-$key"), asked)
    }

    @Test
    fun `RS-04 an inquiry about a settled payment reports the bank's answer and changes nothing`() {
        val pay = credited()
        bank.onInquire = { BankAnswer("SENT") }
        assertEquals("PENDING", json(inquire(pay).andExpect { status { isCreated() } })["result"])
        assertEquals(State.CREDITED, payments.load(pay, lock = false)!!.status)
    }

    @Test
    fun `RS-04 an inquiry needs an acting user, the payer's bank and a payment the bank was sent`() {
        val pay = sent()
        inquire(pay, actor = null).andExpect { status { isForbidden() } }
        inquire(pay, tenant = "sbka").andExpect { status { isNotFound() } }
        bank.onInquire = { throw BankUnavailable("down") }
        inquire(pay).andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("BANK_UNAVAILABLE") }
        }
    }

    @Test
    fun `RS-07 a dashboard refund is the merchant's refund of the payment, linked to it`() {
        val pay = credited("100.00")
        val key = UUID.randomUUID().toString()
        val made =
            json(
                refund(mapOf("payment_id" to pay, "amount" to "40.00", "currency" to "ILS", "note" to "duplicate"), key).andExpect {
                    status { isCreated() }
                },
            )
        assertTrue((made["id"] as String).startsWith("rf_"))
        assertEquals(pay, made["payment_id"])
        assertEquals("PENDING", made["status"])
        assertEquals("40.00", made["amount"])
        assertEquals(made, json(refund(mapOf("payment_id" to pay, "amount" to "40.00", "currency" to "ILS", "note" to "duplicate"), key)))
        assertEquals(
            "u_sup_1",
            jdbc.sql("SELECT checker_sub FROM refunds WHERE id = :id").param("id", made["id"]).query(String::class.java).single(),
            "RP-25 counts the refunds a second person approved",
        )

        refund(mapOf("payment_id" to pay, "amount" to "60.01", "currency" to "ILS")).andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("REFUND_EXCEEDS_PAYMENT") }
        }
        refund(mapOf("payment_id" to pay, "amount" to "1.00", "currency" to "ILS"), tenant = "sbka").andExpect { status { isNotFound() } }
        refund(mapOf("payment_id" to pay, "amount" to 1.0, "currency" to "ILS")).andExpect { status { isBadRequest() } }
        refund(mapOf("payment_id" to sent(), "amount" to "1.00", "currency" to "ILS")).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PAYMENT_NOT_REFUNDABLE") }
        }
    }

    private fun messages(pay: String, tenant: String = "sbkb", query: String = "") =
        mvc.get("/internal/gateway/v1/payments/$pay/messages$query") { header("X-FacePal-Tenant", tenant) }

    @Test
    fun `TX-05 the message trail is the bank's own XML byte for byte, formatted beside it`() {
        val pay = credited()
        val raw =
            "<?xml version=\"1.0\"?>\r\n<Document xmlns=\"urn:x\">" +
                "<Tx><Amt Ccy=\"ILS\">87.50</Amt><Id>1</Id><Id>2</Id>\t</Tx></Document>\n"
        bank.onMessages = {
            listOf(
                BankMessage("pacs.008", "sent", "2026-12-09T10:00:00.000Z", rawXml = raw),
                BankMessage("pacs.002", "received", "2026-12-09T10:00:01.000Z", "ACSC", "not xml"),
            )
        }
        val body = mapper.readTree(messages(pay).andExpect { status { isOk() } }.andReturn().response.contentAsString)
        val first = body["items"][0]
        assertEquals(raw, first["raw_xml"].asText())
        assertEquals("ILS", first.at("/formatted/Document/Tx/Amt/@Ccy").asText())
        assertEquals("87.50", first.at("/formatted/Document/Tx/Amt/value").asText())
        assertEquals("2", first.at("/formatted/Document/Tx/Id/1").asText())
        assertEquals("ACSC", body["items"][1]["status_code"].asText())
        assertTrue(!body["items"][1].has("formatted"), "what is not XML is shown as it came")
        assertEquals("messages:sbkb", bank.calls.last().kind)

        val page = mapper.readTree(messages(pay, query = "?limit=1").andReturn().response.contentAsString)
        assertEquals("1", page["next_cursor"].asText())
        val rest = mapper.readTree(messages(pay, query = "?limit=1&cursor=1").andReturn().response.contentAsString)
        assertEquals("pacs.002", rest["items"][0]["type"].asText())
        assertTrue(!rest.hasNonNull("next_cursor"))
    }

    @Test
    fun `TX-05 a bank reads only its own payments, and a silent bank is said to be silent`() {
        val pay = credited()
        messages(pay, tenant = "sbka").andExpect { status { isNotFound() } }
        assertTrue(bank.calls.none { it.kind.startsWith("messages") }, "the bank is not asked for another bank's payment")
        bank.onMessages = { throw BankUnavailable("timeout") }
        messages(pay).andExpect {
            status { isServiceUnavailable() }
            jsonPath("$.code") { value("BANK_UNAVAILABLE") }
        }
        bank.onMessages = { throw MessagesNotOffered() }
        messages(pay).andExpect {
            status { isNotImplemented() }
            jsonPath("$.code") { value("MESSAGES_NOT_OFFERED") }
        }
    }

    @Test
    fun `TX-05 a message with a document type is never expanded`() {
        val bomb = "<!DOCTYPE d [<!ENTITY a SYSTEM \"file:///etc/hostname\">]><Document>&a;</Document>"
        assertEquals(null, MessageTrail.formatted(bomb))
    }

    private fun evidence(pay: String, tenant: String = "sbkb") =
        mvc.get("/internal/gateway/v1/payments/$pay/evidence") { header("X-FacePal-Tenant", tenant) }

    @Test
    fun `TX-06 the approval is kept encrypted and its signature checked again on each read`() {
        val pay = sent(approval = mapOf("approval_jws" to "head.acct_tok_secret.sig", "attestation" to "passed"))
        val stored = jdbc.sql(
            "SELECT approval_enc FROM payment_approvals WHERE payment_id = :id",
        ).param("id", pay).query(String::class.java).single()
        assertTrue(stored.startsWith("vault:v") && "acct_tok" !in stored, stored)
        checker.calls.clear()
        evidence(pay).andExpect {
            status { isOk() }
            jsonPath("$.signature_valid") { value(true) }
            jsonPath("$.attestation") { value("passed") }
            jsonPath("$.checked_at") { exists() }
        }
        val asked = checker.calls.single()
        assertEquals("head.acct_tok_secret.sig", asked.approvalJws)
        assertEquals("87.50", asked.amount)
        assertEquals("sbkb", asked.payerTenantId)
        checker.answer = { KeptApprovalResult(false, listOf("amount")) }
        try {
            evidence(pay).andExpect {
                jsonPath("$.signature_valid") { value(false) }
                jsonPath("$.differs[0]") { value("amount") }
            }
            checker.answer = { error("down") }
            evidence(pay).andExpect {
                status { isServiceUnavailable() }
                jsonPath("$.code") { value("EVIDENCE_CHECK_UNAVAILABLE") }
            }
        } finally {
            checker.answer = { KeptApprovalResult(true) }
        }
    }

    @Test
    fun `TX-06 another bank finds nothing, and an old payment says its approval was not kept`() {
        val pay = sent()
        evidence(pay, tenant = "sbka").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("PAYMENT_NOT_FOUND") }
        }
        evidence(pay).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("EVIDENCE_NOT_KEPT") }
        }
    }
}
