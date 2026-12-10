package example.facepal.pos

import java.io.IOException
import java.time.Clock
import java.time.Duration
import java.util.UUID

/** The answer to the cashier's refund: the refund, or why it cannot be made (FacePal's code). */
sealed interface RefundOutcome {
    data class Sent(val refund: RefundAnswer) : RefundOutcome

    data class Refused(val code: String) : RefundOutcome
}

/**
 * A refund from the till (merchant-v1 merchantRefund): the merchant's bank sends a new iBURAQ
 * credit back to the customer. One Idempotency-Key per refund the cashier confirms, kept across
 * retries, so pressing again after a lost answer never refunds twice.
 */
class RefundDesk(
    private val api: MerchantApi,
    private val clock: Clock = Clock.systemUTC(),
    private val sleeper: Sleeper = Sleeper.REAL,
    newKey: () -> String = { UUID.randomUUID().toString() },
) {
    private val key = newKey()

    fun refund(paymentId: String, amount: Money, reason: String?): RefundOutcome {
        if (!MerchantApi.PAYMENT_ID.matches(paymentId)) return RefundOutcome.Refused("PAYMENT_ID_INVALID")
        if (amount.value.signum() <= 0) return RefundOutcome.Refused("AMOUNT_INVALID")
        var attempt = 0
        while (true) {
            try {
                return RefundOutcome.Sent(api.refund(paymentId, amount, reason, key))
            } catch (e: MerchantProblem) {
                if (!e.transient || ++attempt >= Sale.ATTEMPTS) return RefundOutcome.Refused(e.code)
            } catch (e: IOException) {
                if (++attempt >= Sale.ATTEMPTS) return RefundOutcome.Refused("NETWORK")
            }
            sleeper.sleep(Duration.ofSeconds(attempt.toLong()))
        }
    }

    fun now() = clock.instant()
}
