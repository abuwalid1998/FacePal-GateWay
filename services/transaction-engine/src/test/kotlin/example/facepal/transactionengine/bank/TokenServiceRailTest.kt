package example.facepal.transactionengine.bank

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

/** The card rail's wire (token-v1): what is sent, and how each answer is read. */
class TokenServiceRailTest {
    private data class Seen(val path: String, val key: String?, val body: String)

    private val seen = CopyOnWriteArrayList<Seen>()

    @Volatile private var answer: Pair<Int, String> = 202 to """{"status":"SENT","authorisation_code":"A1B2C3"}"""
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                seen +=
                    Seen(ex.requestURI.path, ex.requestHeaders.getFirst("Idempotency-Key"), ex.requestBody.readAllBytes().decodeToString())
                val (code, body) = answer
                val bytes = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                if (bytes.isNotEmpty()) ex.responseBody.use { it.write(bytes) }
                ex.close()
            }
            start()
        }
    private val rail = TokenServiceRail(RestClient.builder().baseUrl("http://127.0.0.1:${server.address.port}").build())

    @AfterEach
    fun stop() = server.stop(0)

    private val instruction =
        BankInstruction(
            "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
            "FPL2026121010000001",
            "ctr_01JF8Q2K9D4X7M5N3P2R6S8T0C",
            amount = "25.00",
            currency = "ILS",
            stepUpConfirmed = false,
            callbackUrl = "http://unused",
            card = CardContext("sbkb", "mer_001", "Coffee Corner", "sbka", "term_001_01"),
        )

    @Test
    fun `an instruction names the card, the merchant and its acquirer, and nothing of a bank transfer`() {
        assertEquals(BankAnswer("SENT"), rail.instruct("sbkb", instruction, "ins-1").copy(reasonCode = null))
        val s = seen.single()
        assertEquals("/internal/v1/card-instructions", s.path)
        assertEquals("ins-1", s.key)
        val body = ObjectMapper().readTree(s.body)
        assertEquals("ctr_01JF8Q2K9D4X7M5N3P2R6S8T0C", body["card_ref"].asText())
        assertEquals("sbkb", body["payer_tenant_id"].asText())
        assertEquals("sbka", body["merchant"]["acquirer_tenant_id"].asText())
        assertEquals("25.00", body["amount"].asText())
        assertFalse(s.body.contains("creditor") || s.body.contains("callback") || s.body.contains("step_up"))
    }

    @Test
    fun `answers are read like a bank's`() {
        answer = 200 to """{"status":"DECLINED","reason_code":"CARD_DECLINED:05"}"""
        assertEquals(BankAnswer("DECLINED", "CARD_DECLINED:05"), rail.instruct("sbkb", instruction, "k"))
        answer = 400 to """{"code":"INVALID_REQUEST"}"""
        assertEquals(BankAnswer("DECLINED", "CARD_INSTRUCTION_INVALID"), rail.instruct("sbkb", instruction, "k"))
        answer = 503 to """{"code":"ACQUIRER_UNAVAILABLE"}"""
        assertThrows<BankUnavailable> { rail.instruct("sbkb", instruction, "k") }
        answer = 409 to """{"code":"IDEMPOTENCY_CONFLICT"}"""
        assertThrows<BankUnavailable> { rail.instruct("sbkb", instruction, "k") } // never read as a decline
        answer = 200 to """{"status":"CREDITED","authorisation_code":"A1B2C3"}"""
        assertEquals("CREDITED", rail.inquire("sbkb", instruction.paymentId, "inq-1").status)
        assertTrue(seen.last().path.endsWith("/status-requests"))
        answer = 404 to """{"code":"INSTRUCTION_NOT_FOUND"}"""
        assertEquals(BankAnswer("UNKNOWN_INSTRUCTION"), rail.cancel("sbkb", instruction.paymentId, "cxl-1"))
        assertTrue(seen.last().path.endsWith("/cancellations"))
        server.stop(0)
        assertThrows<BankUnavailable> { rail.inquire("sbkb", instruction.paymentId, "inq-2") }
    }
}
