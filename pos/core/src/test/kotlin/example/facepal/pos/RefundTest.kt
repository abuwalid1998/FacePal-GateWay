package example.facepal.pos

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

class RefundTest {
    private lateinit var server: MockWebServer
    private lateinit var desk: RefundDesk

    @BeforeEach
    fun start() {
        server = MockWebServer()
        server.start()
        desk = RefundDesk(MerchantApi(server.url("/").toString(), "term_001_01"), sleeper = RecordingSleeper(), newKey = { "refund-1" })
    }

    @AfterEach
    fun stop() = server.shutdown()

    private fun refunded() = Samples.json(
        201,
        """{"id":"rf_01JF8Q2K9D4X7M5N3P2R6S8T0A","payment_id":"${Samples.PAYMENT_ID}","status":"PENDING","amount":"20.00","currency":"ILS"}""",
    )

    @Test
    fun `a refund is sent once even when the first answer is lost`() {
        server.enqueue(refunded().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(refunded())

        val out = desk.refund(Samples.PAYMENT_ID, Money("20.00", "ILS"), "returned")

        assertEquals("PENDING", (out as RefundOutcome.Sent).refund.status)
        val first = server.takeRequest()
        val second = server.takeRequest()
        assertEquals("refund-1", first.getHeader("Idempotency-Key"))
        assertEquals("refund-1", second.getHeader("Idempotency-Key"))
        val body = second.body.readUtf8()
        assertTrue(body.contains("\"amount\":\"20.00\"") && body.contains("\"currency\":\"ILS\""), body)
    }

    @Test
    fun `FacePal's refusal reaches the cashier as its code`() {
        server.enqueue(Samples.problem(409, "REFUND_EXCEEDS_PAYMENT"))
        assertEquals(RefundOutcome.Refused("REFUND_EXCEEDS_PAYMENT"), desk.refund(Samples.PAYMENT_ID, Money("200.00", "ILS"), null))
    }

    @Test
    fun `bad input never reaches FacePal`() {
        assertEquals(RefundOutcome.Refused("PAYMENT_ID_INVALID"), desk.refund("pay_1", Money("1.00", "ILS"), null))
        assertEquals(RefundOutcome.Refused("AMOUNT_INVALID"), desk.refund(Samples.PAYMENT_ID, Money("0.00", "ILS"), null))
        assertEquals(0, server.requestCount)
    }
}
