package example.facepal.pos

import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** What the cashier's result screen shows (customer journey: Approved, Declined or Use another method; never a spinner). */
enum class Outcome { APPROVED, DECLINED, USE_ANOTHER_METHOD, PENDING, CANCELLED, EXPIRED }

data class SaleResult(
    val outcome: Outcome,
    val amount: Money,
    val orderReference: String?,
    val requestId: String?,
    val paymentId: String?,
    val endToEndId: String?,
    val at: Instant,
    /** FacePal's error code when the request could not be made or presented. Never shown to the customer. */
    val reason: String? = null,
)

/** Progress for the cashier's screen. */
sealed interface SaleEvent {
    data class Presented(val request: PresentedRequest, val toPhone: Boolean) : SaleEvent

    data class StillPending(val request: PresentedRequest) : SaleEvent

    data class Finished(val result: SaleResult) : SaleEvent
}

fun interface Sleeper {
    fun sleep(d: Duration)

    companion object {
        val REAL = Sleeper { Thread.sleep(it.toMillis()) }
    }
}

/**
 * One sale at the till (customer journey Part B): ask FacePal for a request, present it by NFC and
 * QR (or send it to the customer's phone number), and wait for the result. Blocking: the Android
 * app runs it off the main thread and the cashier's Cancel calls [cancel] from another.
 *
 * - One Idempotency-Key per sale, kept across retries, so a lost answer never makes two requests.
 * - The link and QR text are checked before anything is shown, and the request's amount must be
 *   the one the cashier typed.
 * - The till learns the result from FacePal, never from the phone, and stops presenting the link
 *   as soon as the result is known.
 */
class Sale(
    private val api: MerchantApi,
    private val terminal: Terminal,
    private val linkCheck: LinkCheck,
    private val qr: QrEncoder = ZxingQrEncoder(),
    private val qrCheck: QrPayloadCheck = SignedLinkQr,
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper.REAL,
    newKey: () -> String = { UUID.randomUUID().toString() },
) {
    private val key = newKey()
    private val cancelled = AtomicBoolean(false)

    /** The cashier's Cancel. Takes effect at the next long-poll answer (at most [POLL_SECONDS]). */
    fun cancel() = cancelled.set(true)

    fun run(order: Order, events: (SaleEvent) -> Unit = {}): SaleResult {
        val toPhone = order.payerAlias != null
        val request =
            try {
                withRetries { api.create(order, key) }
            } catch (e: MerchantProblem) {
                return finish(events, failed(order, e.code))
            } catch (e: IOException) {
                return finish(events, failed(order, "NETWORK"))
            }
        val problem = check(order, request, toPhone)
        if (problem != null) {
            runCatching { api.cancel(request.id, "$key:cancel") }
            return finish(events, failed(order, problem, request))
        }
        try {
            if (toPhone) {
                terminal.display.showSentToPhone(request.amount, order.payerAlias!!.masked, request.expiresAt)
            } else {
                terminal.nfc?.present(request.ndefUri ?: request.linkUrl)
                terminal.display.showRequest(request.amount, qr.encode(request.qrPayload), request.expiresAt)
            }
            events(SaleEvent.Presented(request, toPhone))
            return finish(events, await(order, request, events))
        } finally {
            terminal.nfc?.stop()
            terminal.display.clear()
        }
    }

    private fun await(order: Order, request: PresentedRequest, events: (SaleEvent) -> Unit): SaleResult {
        val expiry = request.expiresAt.plus(GRACE)
        val pendingUntil = request.expiresAt.plus(PENDING_WAIT)
        var pendingShown = false
        var lastError = "NETWORK"
        while (true) {
            if (cancelled.get()) return stop(order, request, cashier = true)
            val now = clock.instant()
            val r =
                try {
                    api.result(request.id, POLL_SECONDS)
                } catch (e: MerchantProblem) {
                    if (!e.transient) return failed(order, e.code, request)
                    lastError = e.code
                    null
                } catch (e: IOException) {
                    lastError = "NETWORK"
                    null
                }
            when (r?.posResult) {
                null -> {
                    if (clock.instant().isAfter(pendingUntil)) return failed(order, lastError, request, Outcome.PENDING)
                    sleeper.sleep(BACKOFF)
                }
                "WAITING" -> if (!now.isBefore(expiry)) return stop(order, request, cashier = false)
                "PENDING" -> {
                    if (!pendingShown) events(SaleEvent.StillPending(request)).also { pendingShown = true }
                    if (clock.instant().isAfter(pendingUntil)) return result(order, request, r, Outcome.PENDING)
                }
                else -> return result(order, request, r, outcome(r.posResult))
            }
        }
    }

    /** Cancels the request: by the cashier, or because it outlived its 120 seconds unanswered. */
    private fun stop(order: Order, request: PresentedRequest, cashier: Boolean): SaleResult {
        val r =
            try {
                withRetries { api.cancel(request.id, "$key:cancel") }
            } catch (e: MerchantProblem) {
                // 409: too late to cancel; the customer's approval (or a decline) won.
                runCatching { api.result(request.id, 0) }.getOrNull()
                    ?: return failed(order, e.code, request, Outcome.PENDING)
            } catch (e: IOException) {
                return failed(order, "NETWORK", request, Outcome.PENDING)
            }
        val o = outcome(r.posResult)
        return result(order, request, r, if (o == Outcome.CANCELLED && !cashier) Outcome.EXPIRED else o)
    }

    private fun check(order: Order, r: PresentedRequest, toPhone: Boolean): String? = when {
        r.amount != order.amount -> "AMOUNT_MISMATCH"
        !linkCheck.ok(r.linkUrl, r.id) -> "LINK_REFUSED"
        r.ndefUri != null && r.ndefUri != r.linkUrl -> "LINK_REFUSED"
        !toPhone && !qrCheck.accepts(r.qrPayload, r) -> "QR_REFUSED"
        !r.expiresAt.isAfter(clock.instant()) -> "EXPIRED_ON_ARRIVAL"
        else -> null
    }

    private fun <T> withRetries(call: () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return call()
            } catch (e: MerchantProblem) {
                if (!e.transient || ++attempt >= ATTEMPTS) throw e
                sleeper.sleep(Duration.ofSeconds(e.retryAfterSeconds?.coerceIn(1, 5) ?: attempt.toLong()))
            } catch (e: IOException) {
                if (++attempt >= ATTEMPTS) throw e
                sleeper.sleep(Duration.ofSeconds(attempt.toLong()))
            }
        }
    }

    private fun result(order: Order, request: PresentedRequest, r: PaymentResult, o: Outcome) = SaleResult(
        outcome = o,
        amount = request.amount,
        orderReference = order.orderReference,
        requestId = request.id,
        paymentId = r.paymentId,
        endToEndId = r.endToEndId,
        at = clock.instant(),
    )

    private fun failed(order: Order, code: String, request: PresentedRequest? = null, o: Outcome = Outcome.USE_ANOTHER_METHOD) = SaleResult(
        outcome = o,
        amount = order.amount,
        orderReference = order.orderReference,
        requestId = request?.id,
        paymentId = request?.paymentId,
        endToEndId = null,
        at = clock.instant(),
        reason = code,
    )

    private fun finish(events: (SaleEvent) -> Unit, r: SaleResult): SaleResult {
        events(SaleEvent.Finished(r))
        return r
    }

    companion object {
        const val POLL_SECONDS = 5
        const val ATTEMPTS = 3
        val GRACE: Duration = Duration.ofSeconds(5)

        /** "Waiting, then Declined if no switch within 60 s" (customer journey, when something goes wrong). */
        val PENDING_WAIT: Duration = Duration.ofSeconds(60)
        private val BACKOFF = Duration.ofSeconds(1)

        fun outcome(posResult: String) = when (posResult) {
            "APPROVED" -> Outcome.APPROVED
            "DECLINED" -> Outcome.DECLINED
            "CANCELLED" -> Outcome.CANCELLED
            "EXPIRED" -> Outcome.EXPIRED
            "PENDING", "WAITING" -> Outcome.PENDING
            else -> Outcome.USE_ANOTHER_METHOD
        }
    }
}
