package example.facepal.transactionengine.bank

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import example.facepal.crypto.StrictJws
import example.facepal.crypto.TestKeys
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.springframework.web.client.RestClient
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.security.interfaces.ECPublicKey
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList

class ConnectorBankConnectorTest {
    private val mapper = ObjectMapper()
    private val pair = TestKeys.p256()
    private val signer = TestKeys.signer("instruction-key-1", pair)
    private val clock = Clock.fixed(Instant.parse("2026-12-09T10:00:00Z"), ZoneOffset.UTC)

    data class Seen(val path: String, val contentType: String?, val key: String?, val body: String)

    private val seen = CopyOnWriteArrayList<Seen>()

    @Volatile private var answer: Pair<Int, String> = 200 to """{"status":"SENT"}"""

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                seen +=
                    Seen(
                        ex.requestURI.path,
                        ex.requestHeaders.getFirst("Content-Type"),
                        ex.requestHeaders.getFirst("Idempotency-Key"),
                        ex.requestBody.readAllBytes().decodeToString(),
                    )
                val (code, body) = answer
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, body.length.toLong())
                ex.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }

    @AfterEach
    fun stop() = server.stop(0)

    private fun connector() = ConnectorBankConnector(
        { signer },
        ConnectorDirectory(mapOf("sbkb" to URI("http://127.0.0.1:${server.address.port}"))),
        RestClient.create(),
        mapper,
        clock,
    )

    private fun claims(token: String): Map<String, Any?> {
        val jws = StrictJws.parse(token, ConnectorBankConnector.TYPE)
        assertEquals("instruction-key-1", jws.keyId)
        assertTrue(jws.isSignedBy(pair.public as ECPublicKey), "signed with the instruction key")
        @Suppress("UNCHECKED_CAST")
        return mapper.readValue(jws.payload, Map::class.java) as Map<String, Any?>
    }

    private val payment =
        BankInstruction(
            paymentId = "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
            endToEndId = "FPL20261209100000ABCDEFGHJKMNPQRS",
            debtorAccountRef = "acct_tok_cus_002_1",
            creditorIban = "PS92SBKA000000000000000000101",
            creditorBic = "SBKAPS22",
            creditorName = "Coffee Corner",
            amount = "87.50",
            currency = "ILS",
            stepUpConfirmed = false,
            callbackUrl = "unused",
        )

    @Test
    fun `a payment instruction is a signed JWT for the payer's bank, with the key in the header too`() {
        val c = connector()
        assertEquals(BankAnswer("SENT"), c.instruct("sbkb", payment, "ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"))
        val req = seen.single()
        assertEquals("/v1/instructions", req.path)
        assertEquals("application/jwt", req.contentType)
        assertEquals("ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", req.key)
        val cl = claims(req.body)
        assertEquals("facepal", cl["iss"])
        assertEquals("sbkb", cl["aud"])
        assertEquals(clock.instant().epochSecond, (cl["iat"] as Number).toLong())
        assertEquals(120L, (cl["exp"] as Number).toLong() - (cl["iat"] as Number).toLong())
        assertEquals("instruct", cl["act"])
        assertEquals(req.key, cl["idempotency_key"])
        assertEquals("87.50", cl["amount"], "money stays a string")
        assertEquals("acct_tok_cus_002_1", cl["fpid_bank_ref"])
        assertEquals("PS92SBKA000000000000000000101", cl["merchant_iban"])
        assertTrue(Regex("^[A-Za-z0-9_-]{16,80}$").matches(cl["jti"] as String))
        assertFalse("callback_url" in cl, "the connector knows its own callback")

        // A retry is a new message (new jti) for the same operation (same key).
        c.instruct("sbkb", payment, "ins-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A")
        assertNotEquals(cl["jti"], claims(seen.last().body)["jti"])
        assertEquals(cl["idempotency_key"], claims(seen.last().body)["idempotency_key"])
    }

    @Test
    fun `a refund names only the original transfer, and inquiries carry no transfer`() {
        val c = connector()
        val refund = BankInstruction(
            paymentId = "rf_01JF8Q2K9D4X7M5N3P2R6S8T0A",
            endToEndId = "FPL20261209100500ABCDEFGHJKMNPQRS",
            amount = "10.00",
            currency = "ILS",
            stepUpConfirmed = false,
            callbackUrl = "unused",
            originalEndToEndId = "FPL20261209100000ABCDEFGHJKMNPQRS",
        )
        c.instruct("sbkb", refund, "rfi-rf_01JF8Q2K9D4X7M5N3P2R6S8T0A")
        val cl = claims(seen.last().body)
        assertEquals("FPL20261209100000ABCDEFGHJKMNPQRS", cl["original_end_to_end_id"])
        for (k in listOf("fpid_bank_ref", "merchant_iban", "merchant_bic", "merchant_name", "step_up_confirmed")) assertFalse(k in cl, k)

        answer = 200 to """{"status":"CREDITED"}"""
        assertEquals("CREDITED", c.inquire("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "inq-1-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A").status)
        val inq = claims(seen.last().body)
        assertEquals("inquire", inq["act"])
        assertEquals(setOf("iss", "aud", "iat", "exp", "jti", "act", "idempotency_key", "payment_id"), inq.keys)
    }

    @Test
    fun `RS-06 a recall names only the original transfer and the camt_056 reason`() {
        val c = connector()
        answer = 200 to """{"status":"ACCEPTED"}"""
        val ans = c.recall(
            "sbkb",
            "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A",
            "FPL20261209100000ABCDEFGHJKMNPQRS",
            "FRAD",
            "rcl-rc_01JF8Q2K9D4X7M5N3P2R6S8T0A",
        )
        assertEquals(BankAnswer("ACCEPTED"), ans)
        val req = seen.last()
        assertEquals("rcl-rc_01JF8Q2K9D4X7M5N3P2R6S8T0A", req.key)
        val cl = claims(req.body)
        assertEquals("recall", cl["act"])
        assertEquals("FPL20261209100000ABCDEFGHJKMNPQRS", cl["original_end_to_end_id"])
        assertEquals("FRAD", cl["reason_code"])
        assertEquals(
            setOf("iss", "aud", "iat", "exp", "jti", "act", "idempotency_key", "payment_id", "original_end_to_end_id", "reason_code"),
            cl.keys,
        )
    }

    @Test
    fun `TX-05 a message request names only the payment and gives the bank's XML back unchanged`() {
        val c = connector()
        answer = 200 to
            """{"messages":[{"type":"pacs.008","direction":"sent","timestamp":"2026-12-09T10:00:00Z","raw_xml":"<a>\r\n\t&amp;</a>"}]}"""
        val got = c.messages("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A")!!
        assertEquals("<a>\r\n\t&amp;</a>", got.single().rawXml)
        val cl = claims(seen.last().body)
        assertEquals("messages", cl["act"])
        assertEquals(setOf("iss", "aud", "iat", "exp", "jti", "act", "idempotency_key", "payment_id"), cl.keys)
        answer = 404 to "{}"
        assertEquals(null, c.messages("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A"))
        answer = 501 to "{}"
        assertThrows<MessagesNotOffered> { c.messages("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A") }
        answer = 503 to "{}"
        assertThrows<BankUnavailable> { c.messages("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A") }
    }

    @Test
    fun `only a 2xx or a 404 says anything about the money`() {
        val c = connector()
        answer = 404 to """{"code":"UNKNOWN_INSTRUCTION"}"""
        assertEquals("UNKNOWN_INSTRUCTION", c.cancel("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "cxl-pay_01JF8Q2K9D4X7M5N3P2R6S8T0A").status)
        for (code in listOf(401, 409, 502, 503)) {
            answer = code to """{"code":"X"}"""
            assertThrows<BankUnavailable> { c.inquire("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "inq-2") }
        }
        assertThrows<BankUnavailable>("a bank without a connector") { c.inquire("sbkz", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "inq-3") }
        val keyless =
            ConnectorBankConnector({ error("no key in the HSM") }, ConnectorDirectory(mapOf()), RestClient.create(), mapper, clock)
        assertThrows<BankUnavailable> { keyless.inquire("sbkb", "pay_01JF8Q2K9D4X7M5N3P2R6S8T0A", "inq-4") }
    }

    @Test
    fun `connector addresses come from the tenant files or the override, https only`(@TempDir dir: File) {
        File(dir, "sbka.yaml").writeText("id: sbka\nconnector:\n  url: https://connector.sbka.example:8443/\n")
        File(dir, "sbkb.yaml").writeText("id: sbkb\n")
        val d = ConnectorDirectory.load(dir.path, "sbkb=https://127.0.0.1:18443")
        assertEquals(URI("https://connector.sbka.example:8443"), d.url("sbka"))
        assertEquals(URI("https://127.0.0.1:18443"), d.url("sbkb"))
        assertEquals("https://127.0.0.1:18443/v1/instructions", d.url("sbkb").resolve("/v1/instructions").toString())
        assertThrows<IllegalArgumentException> { ConnectorDirectory.load(dir.path, "sbkb=http://127.0.0.1:18443") }
        assertThrows<IllegalArgumentException> { ConnectorDirectory.load(dir.path, "sbkb") }
    }
}
