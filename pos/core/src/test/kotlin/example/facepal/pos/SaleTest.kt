package example.facepal.pos

import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Duration

class SaleTest {
    private lateinit var server: MockWebServer
    private lateinit var api: MerchantApi
    private val terminal = EmulatorTerminal()
    private val clock = StepClock(step = Duration.ofSeconds(1))
    private val sleeper = RecordingSleeper()

    @BeforeEach
    fun start() {
        server = MockWebServer()
        server.start()
        api = MerchantApi(server.url("/").toString(), "term_001_01")
    }

    @AfterEach
    fun stop() = server.shutdown()

    private fun sale() = Sale(api, terminal, LinkCheck(LinkCheck.SANDBOX), clock = clock, sleeper = sleeper, newKey = { "sale-1" })

    private val order = Order(Money("87.50", "ILS"), orderReference = "till-0042")

    @Test
    fun `tap or scan, the link goes to the tag and the QR, and the approval comes from FacePal`() {
        server.enqueue(Samples.created())
        server.enqueue(Samples.result("WAITING"))
        server.enqueue(Samples.result("APPROVED", "CREDITED", e2e = "E2E-0001"))
        val events = mutableListOf<SaleEvent>()

        val r = sale().run(order) { events += it }

        assertEquals(Outcome.APPROVED, r.outcome)
        assertEquals(Samples.PAYMENT_ID, r.paymentId)
        assertEquals("E2E-0001", r.endToEndId)
        assertEquals("till-0042", r.orderReference)
        val create = server.takeRequest()
        assertEquals("/v1/payment-requests", create.path)
        assertEquals("sale-1", create.getHeader("Idempotency-Key"))
        val body = create.body.readUtf8()
        assertTrue(
            body.contains("\"amount\":\"87.50\"") && body.contains("\"channel\":\"pos_nfc_qr\"") && !body.contains("payer_alias"),
            body,
        )
        assertEquals("/v1/payment-requests/${Samples.REQUEST_ID}/result?wait=5", server.takeRequest().path)
        // Presented by NFC and QR, and both taken down once the result is known.
        val kinds = terminal.events.map { it::class.simpleName }
        assertEquals(listOf("Presented", "Shown", "NfcStopped", "Cleared"), kinds)
        assertEquals(Samples.LINK, (terminal.events[0] as EmulatorTerminal.Event.Presented).link)
        assertTrue(events.first() is SaleEvent.Presented && events.last() is SaleEvent.Finished)
    }

    @Test
    fun `request to phone sends the number to FacePal and shows it masked, with no NFC or QR`() {
        server.enqueue(Samples.created())
        server.enqueue(Samples.result("DECLINED", "DECLINED"))
        val alias = PayerAlias.parse("0599 123 456")!!

        val r = sale().run(order.copy(payerAlias = alias))

        assertEquals(Outcome.DECLINED, r.outcome)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"channel\":\"pos_push\"") && body.contains("\"payer_alias\":\"+970599123456\""), body)
        val shown = terminal.events.filterIsInstance<EmulatorTerminal.Event.SentToPhone>().single()
        assertEquals("+970 ••• ••• 456", shown.maskedAlias)
        assertTrue(terminal.events.none { it is EmulatorTerminal.Event.Presented || it is EmulatorTerminal.Event.Shown })
    }

    @Test
    fun `a lost answer to create is retried with the same key, then the sale goes ahead`() {
        server.enqueue(Samples.created().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST))
        server.enqueue(Samples.problem(503, "UNAVAILABLE"))
        server.enqueue(Samples.created())
        server.enqueue(Samples.result("APPROVED", "CREDITED"))

        assertEquals(Outcome.APPROVED, sale().run(order).outcome)
        val keys = (1..3).map { server.takeRequest().getHeader("Idempotency-Key") }
        assertEquals(listOf("sale-1", "sale-1", "sale-1"), keys)
    }

    @Test
    fun `a refused create tells the cashier to use another method and presents nothing`() {
        server.enqueue(Samples.problem(403, "TERMINAL_MISMATCH"))

        val r = sale().run(order)

        assertEquals(Outcome.USE_ANOTHER_METHOD, r.outcome)
        assertEquals("TERMINAL_MISMATCH", r.reason)
        assertNull(r.requestId)
        assertTrue(terminal.events.isEmpty())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `an answer for another amount or with a foreign link is cancelled, never presented`() {
        for ((answer, code) in listOf(
            Samples.created(amount = "8.75") to "AMOUNT_MISMATCH",
            Samples.created(link = Samples.LINK.replace("pay.sandbox.facepal.example", "pay.evil.test")) to "LINK_REFUSED",
            Samples.created(qr = "000201010212") to "QR_REFUSED",
            Samples.created(expires = Samples.NOW.minusSeconds(1)) to "EXPIRED_ON_ARRIVAL",
        )) {
            terminal.events.clear()
            server.enqueue(answer)
            server.enqueue(Samples.result("CANCELLED", "CANCELLED"))

            val r = sale().run(order)

            assertEquals(Outcome.USE_ANOTHER_METHOD, r.outcome)
            assertEquals(code, r.reason)
            server.takeRequest()
            val cancel = server.takeRequest()
            assertEquals("/v1/payment-requests/${Samples.REQUEST_ID}/cancellations", cancel.path)
            assertEquals("sale-1:cancel", cancel.getHeader("Idempotency-Key"))
            assertTrue(terminal.events.none { it is EmulatorTerminal.Event.Presented || it is EmulatorTerminal.Event.Shown })
        }
    }

    @Test
    fun `the cashier's cancel cancels the request at FacePal`() {
        server.enqueue(Samples.created())
        server.enqueue(Samples.result("CANCELLED", "CANCELLED"))
        val s = sale()

        val r = s.run(order) { if (it is SaleEvent.Presented) s.cancel() }

        assertEquals(Outcome.CANCELLED, r.outcome)
        server.takeRequest()
        assertTrue(server.takeRequest().path!!.endsWith("/cancellations"))
    }

    @Test
    fun `a cancel that loses the race to an approval shows the approval`() {
        server.enqueue(Samples.created())
        server.enqueue(Samples.problem(409, "ALREADY_FINAL"))
        server.enqueue(Samples.result("APPROVED", "CREDITED"))
        val s = sale()

        val r = s.run(order) { if (it is SaleEvent.Presented) s.cancel() }

        assertEquals(Outcome.APPROVED, r.outcome)
    }

    @Test
    fun `a request nobody answers in 120 seconds is cancelled and shown as expired`() {
        val fast = StepClock(step = Duration.ofSeconds(5))
        server.dispatcher =
            object : okhttp3.mockwebserver.Dispatcher() {
                var created = false

                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = when {
                    !created -> Samples.created().also { created = true }
                    request.path!!.endsWith("/cancellations") -> Samples.result("CANCELLED", "CANCELLED")
                    else -> Samples.result("WAITING")
                }
            }

        val r = Sale(api, terminal, LinkCheck(LinkCheck.SANDBOX), clock = fast, sleeper = sleeper, newKey = { "k" }).run(order)

        assertEquals(Outcome.EXPIRED, r.outcome)
    }

    @Test
    fun `pending is shown once and becomes the result if the bank is still checking after a minute`() {
        server.dispatcher =
            object : okhttp3.mockwebserver.Dispatcher() {
                var created = false

                override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest) = if (!created) {
                    created = true
                    Samples.created()
                } else {
                    Samples.result("PENDING", "UNKNOWN")
                }
            }
        val events = mutableListOf<SaleEvent>()
        val fast = StepClock(step = Duration.ofSeconds(10))

        val r = Sale(api, terminal, LinkCheck(LinkCheck.SANDBOX), clock = fast, sleeper = sleeper, newKey = { "k" }).run(order) {
            events +=
                it
        }

        assertEquals(Outcome.PENDING, r.outcome)
        assertEquals(1, events.count { it is SaleEvent.StillPending })
    }

    @Test
    fun `a terminal without NFC still shows the QR`() {
        val noNfc = EmulatorTerminal(hasNfc = false)
        server.enqueue(Samples.created())
        server.enqueue(Samples.result("APPROVED", "CREDITED"))

        val r = Sale(api, noNfc, LinkCheck(LinkCheck.SANDBOX), clock = clock, sleeper = sleeper).run(order)

        assertEquals(Outcome.APPROVED, r.outcome)
        assertEquals(listOf("Shown", "Cleared"), noNfc.events.map { it::class.simpleName })
    }
}
