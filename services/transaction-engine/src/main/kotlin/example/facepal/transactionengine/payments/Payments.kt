package example.facepal.transactionengine.payments

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.common.Money
import example.facepal.crypto.FieldCipher
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.BankInstruction
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.bank.CardContext
import example.facepal.transactionengine.bank.CardRail
import example.facepal.transactionengine.billing.Bill
import example.facepal.transactionengine.billing.Billing
import example.facepal.transactionengine.exceptions.DisputeOpen
import example.facepal.transactionengine.exceptions.Exceptions
import example.facepal.transactionengine.exceptions.Signer
import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.notify.PaymentFact
import example.facepal.transactionengine.refunds.Refund
import example.facepal.transactionengine.refunds.Refunds
import example.facepal.transactionengine.state.State
import example.facepal.transactionengine.state.Transitions
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** An authorised approval handed over by the payment request service (ADR-0016). */
data class Handoff(
    val paymentId: String,
    val requestId: String,
    val payerTenantId: String,
    val merchantTenantId: String,
    val merchantId: String,
    val terminalId: String,
    val orderReference: String? = null,
    val amount: String,
    val currency: String,
    val sourceAccountRef: String,
    val deviceId: String? = null,
    val stepUpConfirmed: Boolean = false,
    /** The risk engine's verdict (stage S): APPROVE runs, HOLD waits, DECLINE is only recorded. */
    val risk: RiskVerdict? = null,
    /** pos_nfc_qr, pos_push or online (RP-07, ADR-0050); anything else is kept as none. */
    val channel: String? = null,
    /** The signed approval and its attestation verdict (TX-06, ADR-0076); kept encrypted. */
    val approval: ApprovalProof? = null,
)

/** Never logged: [approvalJws] names the payer's account. */
data class ApprovalProof(val approvalJws: String, val attestation: String) {
    override fun toString() = "ApprovalProof(attestation=$attestation)"
}

/** risk-v1 `Assessment`, the part the engine needs. Scores only. */
data class RiskVerdict(
    val score: Int,
    val band: String,
    val action: String,
    val modelVersion: String,
    val holdUntil: Instant? = null,
    val declineCode: String? = null,
)

/** A fraud analyst's decision on a held payment (gateway-v1 `HoldDecision`). */
data class HoldDecision(val decision: String, val note: String? = null)

/** The bank's result callback (pacs.002 relayed by the bank). Repeats are no-ops. */
data class BankResult(val paymentId: String, val endToEndId: String? = null, val status: String, val reasonCode: String? = null)

data class Payment(
    val id: String,
    val requestId: String,
    val tenantId: String,
    val merchantTenantId: String,
    val merchantId: String,
    val terminalId: String,
    val orderReference: String?,
    val amount: String,
    val currency: String,
    val status: State,
    val endToEndId: String,
    val sourceRefEnc: String?,
    val deviceId: String?,
    val stepUpConfirmed: Boolean,
    val reasonCode: String?,
    val submitAttempts: Int,
    val sentAt: Instant?,
    val inquiries: Int,
    val exceptionRaised: Boolean,
    val nextActionAt: Instant?,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** `bank`, or `card` for a linked card's ctr_ reference (ADR-0025). */
    val rail: String = "bank",
    /** EX-02 retries sent (at most one, ADR-0047), and until when a technical reject may be retried. */
    val retries: Int = 0,
    val retryUntil: Instant? = null,
    /** pos_nfc_qr, pos_push or online; null for payments handed over without one (ADR-0050). */
    val channel: String? = null,
)

/** Settings that tests shorten; production uses design 4.5's values. */
data class EngineTimings(
    val submitTimeout: Duration = Transitions.TIMEOUTS.getValue(State.SUBMITTED),
    val sentTimeout: Duration = Transitions.TIMEOUTS.getValue(State.SENT),
    val inquiries: List<Duration> = Transitions.INQUIRIES_AFTER_SEND,
    val maxSubmitAttempts: Int = 3,
)

/**
 * The transaction engine (design 4.5). Every state change goes through [transition], which checks
 * the table in state/Transitions.kt and writes the change, its audit row and its events in the
 * caller's transaction. Calls to the bank happen outside transactions, between a step that
 * records what is about to be asked (with a timer, in case this process dies) and a step that
 * applies the answer if the payment is still waiting for it. Every bank call carries an
 * idempotency key derived from the payment, so asking again never moves money twice.
 */
class Payments(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val bank: BankConnector,
    private val creditors: CreditorDirectory,
    private val cipher: FieldCipher,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val callbackUrl: String,
    private val notifications: MerchantNotifications,
    private val exceptions: Exceptions,
    private val timings: EngineTimings = EngineTimings(),
    /** The card rail (the token service); payments from a linked card go there. */
    private val cards: CardRail? = null,
    /** The fee ledger (ADR-0036): a payment is billed as it becomes FINAL. */
    private val billing: Billing? = null,
) {
    private val log = LoggerFactory.getLogger(Payments::class.java)

    // ---- Commands --------------------------------------------------------------------------

    /** Takes over an authorised payment. Idempotent per key; the request ID is also unique. */
    fun accept(h: Handoff, key: String, fingerprint: String): StoredResponse {
        validate(h)
        return idempotency.execute("payment", key, h.payerTenantId, fingerprint) {
            if (load(h.paymentId, lock = false) != null) {
                throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_EXISTS", "this payment was already handed over")
            }
            val now = clock.instant()
            jdbc
                .sql(
                    """
                    INSERT INTO payments (id, request_id, tenant_id, merchant_tenant_id, merchant_id, terminal_id, order_reference, amount,
                                          currency, status, end_to_end_id, source_ref_enc, device_id, step_up_confirmed, risk_score,
                                          risk_band, risk_model_version, rail, channel, created_at, updated_at)
                    VALUES (:id, :rq, :tenant, :mt, :merchant, :terminal, :order, :amount, :currency, 'CREATED', :e2e, :ref, :device, :stepup,
                            :score, :band, :model, :rail, :channel, :now, :now)
                    """.trimIndent(),
                ).param("id", h.paymentId)
                .param("rq", h.requestId)
                .param("tenant", h.payerTenantId)
                .param("mt", h.merchantTenantId)
                .param("merchant", h.merchantId)
                .param("terminal", h.terminalId)
                .param("order", h.orderReference)
                .param("amount", h.amount)
                .param("currency", h.currency)
                .param("e2e", Ids.endToEndId(now))
                .param("ref", cipher.encrypt(h.sourceAccountRef, h.paymentId))
                .param("device", h.deviceId)
                .param("stepup", h.stepUpConfirmed)
                .param("score", h.risk?.score, java.sql.Types.INTEGER)
                .param("band", h.risk?.band, java.sql.Types.VARCHAR)
                .param("model", h.risk?.modelVersion, java.sql.Types.VARCHAR)
                .param("rail", railOf(h.sourceAccountRef))
                .param("channel", h.channel?.takeIf { it in CHANNELS }, java.sql.Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .update()
            h.approval?.let { keep(h.paymentId, h.payerTenantId, it, now) }
            audit(h.paymentId, h.payerTenantId, null, State.CREATED, null, now)
            val created = load(h.paymentId, lock = true)!!
            val next =
                when (h.risk?.action) {
                    "HOLD" -> {
                        // High band: the payer's bank decides; no decision by the hold's end declines (BR-06).
                        val until = minOf(h.risk.holdUntil!!, now + Transitions.TIMEOUTS.getValue(State.HELD))
                        transition(created, State.HELD, next = until).also { paymentEvent(it, "PAYMENT_HELD", "risk") }
                    }
                    // Critical, a limit or a blocked device: recorded so the POS and the merchant see
                    // the outcome; the bank is never asked and the account reference is dropped.
                    "DECLINE" ->
                        transition(created, State.DECLINED, next = null, reason = h.risk.declineCode)
                            .also { paymentEvent(it, "PAYMENT_DECLINED", "risk") }
                    else -> transition(created, State.AUTHORISED, next = now)
                }
            log.info("payment accepted payment_id={} tenant={} status={}", h.paymentId, h.payerTenantId, next.status)
            StoredResponse(202, mapper.writeValueAsString(Views.payment(next)))
        }
    }

    /**
     * A fraud analyst of the payer's bank releases or declines a held payment (stage S). Other
     * banks learn nothing, not even that the payment exists. Idempotent per key.
     */
    fun decideHold(id: String, tenant: String, d: HoldDecision, key: String, fingerprint: String): StoredResponse {
        if (d.decision != "release" && d.decision != "decline") {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "decision is release or decline")
        }
        if ((d.note?.length ?: 0) > 500) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "note")
        return idempotency.execute("hold:$id", key, tenant, fingerprint) {
            val p = load(id, lock = true)?.takeIf { it.tenantId == tenant }
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            if (p.status !=
                State.HELD
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_HELD", "the payment is ${p.status.name.lowercase()}")
            }
            val now = clock.instant()
            val after =
                if (d.decision == "release") {
                    transition(p, State.AUTHORISED, next = now).also { paymentEvent(it, "PAYMENT_HOLD_DECIDED", "risk", "release") }
                } else {
                    transition(p, State.DECLINED, next = null, reason = "RISK_HOLD_DECLINED").also {
                        paymentEvent(it, "PAYMENT_HOLD_DECIDED", "risk", "decline")
                        paymentEvent(it, "PAYMENT_DECLINED", "risk")
                    }
                }
            // The note stays with the bank's case tool: it may name the customer.
            log.info("hold decided payment_id={} tenant={} decision={}", id, tenant, d.decision)
            StoredResponse(200, mapper.writeValueAsString(Views.payment(after)))
        }
    }

    /**
     * gateway-v1 `sendStatusInquiry` (RS-04, ADR-0047): a pacs.028 asked of the payer's bank by a
     * person. The bank key carries the action's Idempotency-Key, so the same action asks once; the
     * answer moves the payment only from SENT or UNKNOWN, as the engine's own inquiries do.
     */
    fun manualInquiry(id: String, tenant: String, key: String): StoredResponse {
        val p = load(id, lock = false)?.takeIf { it.tenantId == tenant }
            ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
        if (p.status !in INQUIRABLE) {
            throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_SENT", "the bank has not been sent this payment")
        }
        val connector = if (p.rail == "card") cards?.connector ?: error("no card rail configured") else bank
        val answer =
            try {
                connector.inquire(p.tenantId, p.id, "inq-${p.id}-m-$key")
            } catch (e: BankUnavailable) {
                log.warn("manual inquiry failed payment_id={} error={}", p.id, e.message)
                throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "BANK_UNAVAILABLE", "the bank did not answer; try again")
            }
        return idempotency.execute("inquiry:$id", key, tenant, id) {
            val current = load(id, lock = true)!!
            if (current.status == State.SENT || current.status == State.UNKNOWN) applyOutcome(current, answer, via = "pacs.028 manual")
            val result = if (answer.status == "CREDITED" || answer.status == "REJECTED") answer.status else "PENDING"
            log.info("manual inquiry payment_id={} result={}", id, result)
            StoredResponse(
                201,
                mapper.writeValueAsString(
                    linkedMapOf(
                        "id" to "inq_" + sha256("$id:$key").take(24),
                        "payment_id" to id,
                        "sent_at" to clock.instant().toString(),
                        "result" to result,
                    ),
                ),
            )
        }
    }

    /**
     * gateway-v1 `retryTechnicalReject` (EX-02, ADR-0047): sends a technically rejected payment
     * again, once, within 30 minutes, with the same approval and end-to-end ID. The worker sends
     * it with the key `ins-<payment>-r1`. Closes the payment's EX-02 exception.
     */
    fun retry(id: String, tenant: String, maker: Signer, checker: Signer, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("retry:$id", key, tenant, fingerprint) {
            val p = load(id, lock = true)?.takeIf { it.tenantId == tenant }
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            if (p.status != State.REJECTED || p.rail != "bank" || p.retries > 0 || p.reasonCode !in Exceptions.TECHNICAL) {
                throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_RETRIABLE", "only a technical reject is retried, once")
            }
            val now = clock.instant()
            if (p.retryUntil == null || !now.isBefore(p.retryUntil) || p.sourceRefEnc == null) {
                throw ApiProblem(HttpStatus.CONFLICT, "RETRY_WINDOW_PASSED", "a technical reject is retried within 30 minutes")
            }
            transition(p, State.SUBMITTED, next = now, attempts = 0, inquiries = 0)
            jdbc.sql("UPDATE payments SET retries = retries + 1, retry_until = NULL WHERE id = :id").param("id", p.id).update()
            exceptions.resolveByFix(p.id, "EX-02", "retry_technical_reject", maker, checker, key)
            log.info("technical reject retried payment_id={}", p.id)
            StoredResponse(200, "{}")
        }

    /** The bank's callback. Unknown payments are 404; anything already applied is a no-op. */
    /** [callerTenant]: the reporting bank, which must be the payer's bank (the one instructed); null for the in-cell simulator. */
    fun bankResult(r: BankResult, callerTenant: String? = null) {
        val outcome = r.status
        if (outcome != "CREDITED" && outcome != "REJECTED") throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "status")
        tx.executeWithoutResult {
            val p =
                load(r.paymentId, lock = true)?.takeIf { callerTenant == null || it.tenantId == callerTenant }
                    ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            if (r.endToEndId != null && r.endToEndId != p.endToEndId) {
                throw ApiProblem(HttpStatus.CONFLICT, "END_TO_END_MISMATCH", "the result names another transfer")
            }
            applyOutcome(p, BankAnswer(outcome, r.reasonCode), via = "callback")
        }
    }

    fun get(id: String, callerTenant: String): Payment {
        val p = load(id, lock = false)
        if (p == null || (callerTenant != p.tenantId && callerTenant != p.merchantTenantId)) {
            throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
        }
        return p
    }

    // ---- The worker ------------------------------------------------------------------------

    /** IDs of payments whose timer has run out. */
    fun due(limit: Int = 50): List<String> = jdbc
        .sql("SELECT id FROM payments WHERE next_action_at <= :now ORDER BY next_action_at LIMIT :limit")
        .param("now", Timestamp.from(clock.instant()))
        .param("limit", limit)
        .query(String::class.java)
        .list()

    private sealed interface Action {
        data class Instruct(val instruction: BankInstruction) : Action

        data class Inquire(val attempt: Int) : Action

        data object Compensate : Action
    }

    /**
     * Moves one payment on if its timer has run out. Safe to run in many processes at once: the
     * row is claimed with SKIP LOCKED and every bank call is idempotent.
     */
    fun drive(id: String) {
        val claimed: Pair<Payment, Action>? = tx.execute { plan(id) }
        val (p, action) = claimed ?: return
        val bank = if (p.rail == "card") cards?.connector ?: error("no card rail configured") else this.bank
        val answer =
            try {
                when (action) {
                    is Action.Instruct -> bank.instruct(p.tenantId, action.instruction, "ins-${p.id}${round(p)}")
                    is Action.Inquire -> bank.inquire(p.tenantId, p.id, "inq-${p.id}${round(p)}-${action.attempt}")
                    Action.Compensate -> bank.cancel(p.tenantId, p.id, "cxl-${p.id}${round(p)}")
                }
            } catch (e: BankUnavailable) {
                // The timer set in plan() brings the payment back; nothing else to do now.
                log.warn("bank call failed payment_id={} action={} error={}", p.id, action.javaClass.simpleName, e.message)
                return
            }
        tx.executeWithoutResult {
            val current = load(id, lock = true) ?: return@executeWithoutResult
            when (action) {
                is Action.Instruct -> if (current.status == State.SUBMITTED) applyInstructionAnswer(current, answer)
                is Action.Inquire -> applyInquiryAnswer(current, action.attempt, answer)
                Action.Compensate -> if (current.status == State.SUBMITTED) applyCancellation(current, answer)
            }
        }
    }

    /** Decides what to do and records it, with a timer, before anything is asked of the bank. */
    private fun plan(id: String): Pair<Payment, Action>? {
        val p = claim(id) ?: return null
        val now = clock.instant()
        return when (p.status) {
            State.AUTHORISED -> {
                val submitted = transition(p, State.SUBMITTED, next = now + timings.submitTimeout, attempts = 1)
                submitted to Action.Instruct(instruction(submitted))
            }
            State.SUBMITTED ->
                if (p.submitAttempts < timings.maxSubmitAttempts) {
                    // EX-10: ask again with the same idempotency key.
                    val again = transition(p, State.SUBMITTED, next = now + timings.submitTimeout, attempts = p.submitAttempts + 1)
                    again to Action.Instruct(instruction(again))
                } else {
                    // Compensation (L.4): ask the bank to cancel, which releases any hold and stops
                    // a late execution; decline only once the bank confirms.
                    schedule(p, now + timings.submitTimeout)
                    p to Action.Compensate
                }
            State.SENT -> {
                // BR-01: no pacs.002 within 10 s of sending.
                val unknown = transition(p, State.UNKNOWN, next = inquiryDue(p, 0))
                iburaqEvent(unknown, "IBURAQ_STATUS_UNKNOWN", statusCode = "PDNG", attempt = null)
                null
            }
            State.UNKNOWN -> {
                // BR-02 / EX-01: no outcome by 60 s after sending (plus the SENT timeout). People
                // take over; inquiries the bank has not answered yet go on, and a late pacs.002
                // through the callback still settles the payment.
                if (now >= exceptionDue(p)) raiseException(p, "EX-01")
                if (p.inquiries < timings.inquiries.size) {
                    // Counted only when the bank answers; until then the same inquiry (same key)
                    // is asked again when this timer runs out.
                    schedule(p, now + timings.submitTimeout)
                    p to Action.Inquire(p.inquiries + 1)
                } else {
                    schedule(p, if (now >= exceptionDue(p)) null else exceptionDue(p))
                    null
                }
            }
            State.REJECTED -> {
                // ADR-0047: the 30 minutes to retry a technical reject are over; forget the account.
                forget(p)
                null
            }
            State.HELD -> {
                // BR-06: nobody decided before the hold ran out. Nothing was asked of the bank.
                val d = transition(p, State.DECLINED, next = null, reason = "HOLD_EXPIRED")
                paymentEvent(d, "PAYMENT_DECLINED", "risk")
                null
            }
            else -> {
                schedule(p, null)
                null
            }
        }
    }

    private fun applyInstructionAnswer(p: Payment, a: BankAnswer) {
        when (a.status) {
            "SENT" -> sent(p)
            "DECLINED" -> declined(p, a.reasonCode ?: "BANK_DECLINED", bankEvent = true)
            "STEP_UP_REQUIRED" -> declined(p, "STEP_UP_REQUIRED", bankEvent = true)
            "CREDITED", "REJECTED" -> applyOutcome(p, a, via = "instruction")
            else -> log.warn("unexpected instruction answer payment_id={} status={}", p.id, a.status)
        }
    }

    /** A pacs.028 answer: the outcome, or "still pending", which counts the inquiry as made. */
    private fun applyInquiryAnswer(p: Payment, attempt: Int, a: BankAnswer) {
        if (a.status == "CREDITED" || a.status == "REJECTED") return applyOutcome(p, a, via = "pacs.028")
        if (p.status != State.UNKNOWN || p.inquiries >= attempt) return // settled meanwhile, or a repeat
        val next = if (attempt < timings.inquiries.size) inquiryDue(p, attempt) else exceptionDue(p)
        val asked = transition(p, State.UNKNOWN, next = next, inquiries = attempt)
        iburaqEvent(asked, "IBURAQ_STATUS_UNKNOWN", statusCode = "PDNG", attempt = attempt)
    }

    private fun applyCancellation(p: Payment, a: BankAnswer) {
        when (a.status) {
            // The bank holds nothing and will refuse the instruction from now on.
            "CANCELLED", "UNKNOWN_INSTRUCTION" -> declined(p, "BANK_TIMEOUT", bankEvent = false)
            else -> applyInstructionAnswer(p, a)
        }
    }

    /** CREDITED or REJECTED from any source; SENT from an inquiry means "still unknown". */
    private fun applyOutcome(p: Payment, a: BankAnswer, via: String) {
        val target =
            when (a.status) {
                "CREDITED" -> State.CREDITED
                "REJECTED" -> State.REJECTED
                else -> return
            }
        var current = p
        if (current.status == State.SUBMITTED) current = sent(current) // the result proves it was sent
        if (current.status == target) return // a repeat
        if (current.status != State.SENT && current.status != State.UNKNOWN) {
            log.error("bank result does not fit payment_id={} status={} result={} via={}", p.id, current.status, target, via)
            raiseException(current, "EX-03")
            return
        }
        // EX-02 (ADR-0047): a technical reject keeps the account reference for 30 minutes, once,
        // so it can be sent again; every other outcome drops it now.
        val retriable = target == State.REJECTED && current.rail == "bank" && current.retries == 0 && a.reasonCode in Exceptions.TECHNICAL
        val retryUntil = if (retriable) clock.instant() + RETRY_WINDOW else null
        val done = transition(current, target, next = retryUntil, reason = a.reasonCode, clearRef = !retriable)
        if (retryUntil != null) {
            jdbc.sql(
                "UPDATE payments SET retry_until = :until WHERE id = :id",
            ).param("until", Timestamp.from(retryUntil)).param("id", p.id).update()
        }
        if (target == State.CREDITED) {
            iburaqEvent(done, "IBURAQ_ACCEPTED", statusCode = "ACSC", attempt = null)
        } else {
            iburaqEvent(done, "IBURAQ_REJECTED", statusCode = a.reasonCode ?: "RJCT", attempt = null)
            raiseException(done, Exceptions.forReject(a.reasonCode))
        }
        log.info("payment settled payment_id={} status={} via={}", p.id, target, via)
    }

    private fun sent(p: Payment): Payment {
        val now = clock.instant()
        // The account reference stays until the outcome (ADR-0047): a technical reject may be sent again.
        val s = transition(p, State.SENT, next = now + timings.sentTimeout, sentAt = now)
        bankEvent(s, "BANK_ACCEPTED", "SENT")
        return s
    }

    private fun declined(p: Payment, reason: String, bankEvent: Boolean) {
        val d = transition(p, State.DECLINED, next = null, reason = reason, clearRef = true)
        if (bankEvent) bankEvent(d, "BANK_REJECTED", reason)
        paymentEvent(d, "PAYMENT_DECLINED", "bank")
        // ADR-0028: the bank never answered and confirmed the cancellation (EX-10), or it declined
        // (EX-02 or EX-03). A step-up request is not a fault: the customer approves again.
        when {
            reason == "BANK_TIMEOUT" -> raiseException(d, "EX-10")
            bankEvent && reason != "STEP_UP_REQUIRED" -> raiseException(d, Exceptions.forReject(reason))
        }
    }

    // ---- State changes ---------------------------------------------------------------------

    /** The only way a payment's status changes. Checks the table; writes audit and events. */
    private fun transition(
        p: Payment,
        to: State,
        next: Instant?,
        reason: String? = null,
        attempts: Int? = null,
        inquiries: Int? = null,
        sentAt: Instant? = null,
        clearRef: Boolean = false,
    ): Payment {
        Transitions.check(p.status, to)
        val now = clock.instant()
        val clear = clearRef || to.terminal
        jdbc
            .sql(
                """
                UPDATE payments SET status = :to, next_action_at = :next, reason_code = COALESCE(:reason, reason_code),
                       submit_attempts = COALESCE(:attempts, submit_attempts), inquiries = COALESCE(:inquiries, inquiries),
                       sent_at = COALESCE(:sent, sent_at), source_ref_enc = CASE WHEN :clear THEN NULL ELSE source_ref_enc END,
                       updated_at = :now
                WHERE id = :id AND status = :from
                """.trimIndent(),
            ).param("to", to.name)
            .param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("reason", reason, java.sql.Types.VARCHAR)
            .param("attempts", attempts, java.sql.Types.INTEGER)
            .param("inquiries", inquiries, java.sql.Types.INTEGER)
            .param("sent", sentAt?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("clear", clear)
            .param("now", Timestamp.from(now))
            .param("id", p.id)
            .param("from", p.status.name)
            .update()
            .also { check(it == 1) { "payment ${p.id} changed under a lock" } }
        val seq = audit(p.id, p.tenantId, p.status, to, reason, now)
        val updated = load(p.id, lock = false)!!
        if (to == State.SUBMITTED && p.status != State.SUBMITTED) paymentEvent(updated, "PAYMENT_SUBMITTED_TO_BANK", "bank")
        notifications.enqueue(fact(updated, seq, "PAYMENT_STATUS"))
        return updated
    }

    private fun schedule(p: Payment, next: Instant?) {
        jdbc
            .sql("UPDATE payments SET next_action_at = :next WHERE id = :id")
            .param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("id", p.id)
            .update()
    }

    private fun inquiryDue(p: Payment, index: Int): Instant = (p.sentAt ?: clock.instant()) + timings.inquiries[index]

    private fun exceptionDue(p: Payment): Instant = (p.sentAt ?: clock.instant()) + timings.inquiries.last() + timings.sentTimeout

    /** Writes the audit row and returns its number (1, 2, 3 ... per payment). */
    private fun audit(id: String, tenant: String, from: State?, to: State, reason: String?, at: Instant): Int = jdbc
        .sql(
            """
            INSERT INTO payment_transitions (id, payment_id, seq, tenant_id, from_status, to_status, reason_code, at)
            VALUES (:id, :payment, (SELECT COALESCE(MAX(seq), 0) + 1 FROM payment_transitions WHERE payment_id = :payment),
                    :tenant, :from, :to, :reason, :at)
            RETURNING seq
            """.trimIndent(),
        ).param("id", Ids.new("ptr", at))
        .param("payment", id)
        .param("tenant", tenant)
        .param("from", from?.name)
        .param("to", to.name)
        .param("reason", reason)
        .param("at", Timestamp.from(at))
        .query(Int::class.java)
        .single()

    /** The payment's latest transition number. */
    internal fun lastSeq(id: String): Int = jdbc
        .sql("SELECT COALESCE(MAX(seq), 0) FROM payment_transitions WHERE payment_id = :id")
        .param("id", id)
        .query(Int::class.java)
        .single()

    /** What the merchant API learns about [p] (ADR-0017): IDs, status and amounts only. */
    internal fun fact(p: Payment, seq: Int, kind: String, refund: Refund? = null) = PaymentFact(
        id = notifications.newId(),
        kind = kind,
        paymentId = p.id,
        requestId = p.requestId,
        merchantId = p.merchantId,
        merchantTenantId = p.merchantTenantId,
        seq = seq,
        status = p.status.name,
        posResult = Views.posResult(p.status),
        reasonCode = p.reasonCode,
        endToEndId = p.endToEndId,
        amount = p.amount,
        currency = p.currency,
        orderReference = p.orderReference,
        occurredAt = clock.instant().toString(),
        refundId = refund?.id,
        refundAmount = refund?.amount,
        refundStatus = refund?.let { Refunds.publicStatus(it.status) },
        fee = if (p.status == State.FINAL && refund == null) billing?.find(p.id)?.quote?.fee else null,
    )

    /** Fully refunded: the last step of the payment (design 4.5, CREDITED or FINAL to REFUNDED). */
    internal fun refunded(p: Payment): Payment = transition(p, State.REFUNDED, next = null)

    // ---- Reconciliation (ADR-0034) ---------------------------------------------------------

    /**
     * A payment of [tenant] that reconciliation matched to iBURAQ's and the bank's records:
     * CREDITED moves to FINAL and its fee is billed, in one transaction (design 4.4, ADR-0036).
     * A fee on a plan the merchant's bank does not list raises EX-09. The status it had before,
     * or null when [tenant] has no such payment. Any other status is left alone: a rerun finds
     * FINAL, a refund REFUNDED.
     */
    fun reconciled(id: String, tenant: String): State? = tx.execute {
        val p = load(id, lock = true)?.takeIf { it.tenantId == tenant } ?: return@execute null
        if (p.status == State.CREDITED) {
            val bill = billing?.bill(p) ?: error("no fee ledger: a payment cannot become FINAL unbilled")
            val done = transition(p, State.FINAL, next = null)
            paymentEvent(done, "PAYMENT_FINAL", "settled", bill = bill)
            bill.quote.mismatch?.let { raiseException(done, "EX-09", it) }
            log.info("payment reconciled payment_id={} status=FINAL fee_status={}", id, bill.status)
        }
        p.status
    }

    /**
     * The EX-09 fix `adjust_fee` (ADR-0036): bills a payment of [tenant] again on the plan its
     * merchant's bank lists and publishes `payment.fee_adjusted`. Runs inside the fix's
     * transaction (gateway-v1 `applyExceptionFix`, maker and checker).
     */
    fun adjustFee(id: String, tenant: String) {
        tx.executeWithoutResult {
            val p =
                load(id, lock = true)?.takeIf { it.tenantId == tenant }
                    ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            val bill = billing?.adjust(p) ?: error("no fee ledger")
            paymentEvent(p, "PAYMENT_FEE_ADJUSTED", "settled", bill = bill)
            log.info("payment fee adjusted payment_id={} fee_status={}", id, bill.status)
        }
    }

    /**
     * A reconciliation break on a payment of [tenant]: EX-07, once, with the break's [kind] as its
     * reason. The exception's ID, or null when [tenant] has no such payment.
     */
    fun reconciliationBreak(id: String, tenant: String, kind: String): String? = tx.execute {
        val p = load(id, lock = true)?.takeIf { it.tenantId == tenant } ?: return@execute null
        raiseException(p, "EX-07", kind)
        exceptions.idOf(p.id, "EX-07")
    }

    /**
     * gateway-v1 `openDispute` (EX-08, ADR-0063): a person opens a customer dispute on a payment
     * of [tenant] that took the customer's money. The same [key] answers the same dispute; a
     * payment has one dispute, open or closed. Published as `exception.raised` with its kind; the
     * note stays in the RS-08 history.
     */
    fun openDispute(tenant: String, id: String, d: DisputeOpen, actor: Signer, key: String): Map<String, Any?> = tx.execute {
        val p =
            load(id, lock = true)?.takeIf { it.tenantId == tenant }
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
        exceptions.disputeOpenedWith(tenant, p.id, key)?.let { return@execute it }
        exceptions.checkDispute(d, p.rail)
        if (p.status.name !in Exceptions.DISPUTABLE) {
            throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_DISPUTABLE", "only a payment that took the customer's money")
        }
        val exId =
            exceptions.openDispute(p, d, actor, key)
                ?: throw ApiProblem(HttpStatus.CONFLICT, "DISPUTE_EXISTS", "the payment already has a dispute")
        jdbc.sql("UPDATE payments SET exception_raised = TRUE WHERE id = :id").param("id", p.id).update()
        event(
            "facepal.exception.v1",
            p,
            "EXCEPTION_RAISED",
            mapOf(
                "exception_id" to exId,
                "exception_type" to "EX-08",
                "exception_status" to "OPEN",
                "owner" to null,
                "dispute_kind" to d.kind,
                "dispute_outcome" to null,
            ),
            station = "bank",
        )
        log.info("dispute opened payment_id={} exception_id={} kind={}", p.id, exId, d.kind)
        exceptions.get(tenant, exId)
    }!!

    /** Kept in the exceptions queue (ADR-0028) and published, once per payment and type. */
    private fun raiseException(p: Payment, type: String, reason: String? = null) {
        // A retried payment rejected again reopens the exception its retry closed (ADR-0047).
        val id = exceptions.raise(p, type, reason) ?: (if (p.retries > 0) exceptions.reopen(p, type) else null) ?: return
        jdbc.sql("UPDATE payments SET exception_raised = TRUE WHERE id = :id").param("id", p.id).update()
        event(
            "facepal.exception.v1",
            p,
            "EXCEPTION_RAISED",
            mapOf(
                "exception_id" to id,
                "exception_type" to type,
                "exception_status" to "OPEN",
                "owner" to null,
            ),
            station = if (type == "EX-01" || type == "EX-02") "iburaq" else "bank",
        )
    }

    // ---- Events (contracts/events; IDs and amounts only, never account references) ----------

    /** A payment event; [bill] only on payment.final and payment.fee_adjusted, the whole bill (ADR-0036, ADR-0038). */
    private fun paymentEvent(p: Payment, type: String, station: String, holdDecision: String? = null, bill: Bill? = null) = event(
        "facepal.payment.v1",
        p,
        type,
        mapOf(
            "request_id" to p.requestId,
            "status" to p.status.name,
            "merchant_id" to p.merchantId,
            "terminal_id" to p.terminalId,
            "channel" to p.channel,
            "reason_code" to p.reasonCode,
            "hold_decision" to holdDecision,
            "fee" to bill?.quote?.fee,
            "fee_plan" to bill?.quote?.plan,
            "fee_rate_percent" to bill?.quote?.ratePercent,
            "fee_status" to bill?.status,
            "bank_fee_plan" to bill?.quote?.bankPlan,
            "revenue_share" to bill?.quote?.revenueShare,
            "revenue_share_percent" to bill?.quote?.sharePercent,
            "merchant_tenant_id" to bill?.let { p.merchantTenantId },
        ),
        station,
    )

    private fun bankEvent(p: Payment, type: String, statusCode: String) =
        event("facepal.bank.v1", p, type, mapOf("status_code" to statusCode, "hold_reference" to null), station = "bank")

    private fun iburaqEvent(p: Payment, type: String, statusCode: String, attempt: Int?) = event(
        "facepal.iburaq.v1",
        p,
        type,
        mapOf(
            "iso_message_type" to if (type ==
                "IBURAQ_STATUS_UNKNOWN"
            ) {
                "pacs.028"
            } else {
                "pacs.002"
            },
            "status_code" to statusCode,
            "inquiry_attempt" to attempt,
        ),
        station = "iburaq",
    )

    private fun event(topic: String, p: Payment, type: String, fields: Map<String, Any?>, station: String) {
        val payload =
            mapOf(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to p.tenantId,
                "traceparent" to TraceHolder.get(),
                "type" to type,
                "payment_id" to p.id,
                "end_to_end_id" to p.endToEndId,
                "station" to station,
                "duration_ms" to null,
                "amount" to p.amount,
                "currency" to p.currency,
            ) + fields
        outbox.write(OutboxEvent(topic, p.tenantId, p.id, type, mapper.writeValueAsString(payload), TraceHolder.get()))
    }

    // ---- Rows ------------------------------------------------------------------------------

    private fun instruction(p: Payment): BankInstruction {
        val c = creditors.find(p.merchantId) ?: error("merchant ${p.merchantId} vanished")
        val ref = p.sourceRefEnc?.let { cipher.decrypt(it, p.id) } ?: error("payment ${p.id} has no account reference")
        if (p.rail == "card") {
            // The card is paid through the merchant's acquirer, not into the merchant's account.
            val card = CardContext(p.tenantId, p.merchantId, c.name, p.merchantTenantId, p.terminalId)
            return BankInstruction(
                p.id,
                p.endToEndId,
                ref,
                amount = p.amount,
                currency = p.currency,
                stepUpConfirmed = p.stepUpConfirmed,
                callbackUrl = callbackUrl,
                card = card,
            )
        }
        return BankInstruction(p.id, p.endToEndId, ref, c.iban, c.bic, c.name, p.amount, p.currency, p.stepUpConfirmed, callbackUrl)
    }

    /** The token service's result on the card rail: only for card payments. */
    fun cardResult(r: BankResult) {
        if (load(r.paymentId, lock = false)?.rail !=
            "card"
        ) {
            throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such card payment")
        }
        bankResult(r, null)
    }

    private fun claim(id: String): Payment? = jdbc
        .sql("SELECT * FROM payments WHERE id = :id AND next_action_at <= :now FOR UPDATE SKIP LOCKED")
        .param("id", id)
        .param("now", Timestamp.from(clock.instant()))
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    internal fun load(id: String, lock: Boolean): Payment? = jdbc
        .sql("SELECT * FROM payments WHERE id = :id" + if (lock) " FOR UPDATE" else "")
        .param("id", id)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun row(rs: ResultSet) = Payment(
        id = rs.getString("id"),
        requestId = rs.getString("request_id"),
        tenantId = rs.getString("tenant_id"),
        merchantTenantId = rs.getString("merchant_tenant_id"),
        merchantId = rs.getString("merchant_id"),
        terminalId = rs.getString("terminal_id"),
        orderReference = rs.getString("order_reference"),
        amount = rs.getString("amount"),
        currency = rs.getString("currency"),
        status = State.valueOf(rs.getString("status")),
        endToEndId = rs.getString("end_to_end_id"),
        sourceRefEnc = rs.getString("source_ref_enc"),
        deviceId = rs.getString("device_id"),
        stepUpConfirmed = rs.getBoolean("step_up_confirmed"),
        reasonCode = rs.getString("reason_code"),
        submitAttempts = rs.getInt("submit_attempts"),
        sentAt = rs.getTimestamp("sent_at")?.toInstant(),
        inquiries = rs.getInt("inquiries"),
        exceptionRaised = rs.getBoolean("exception_raised"),
        nextActionAt = rs.getTimestamp("next_action_at")?.toInstant(),
        createdAt = rs.getTimestamp("created_at").toInstant(),
        updatedAt = rs.getTimestamp("updated_at").toInstant(),
        rail = rs.getString("rail"),
        retries = rs.getInt("retries"),
        retryUntil = rs.getTimestamp("retry_until")?.toInstant(),
        channel = rs.getString("channel"),
    )

    /** Keys of the retry's own bank calls: the first instruction's answers stay with it. */
    private fun round(p: Payment) = if (p.retries == 0) "" else "-r${p.retries}"

    private fun forget(p: Payment) {
        jdbc
            .sql("UPDATE payments SET source_ref_enc = NULL, retry_until = NULL, next_action_at = NULL WHERE id = :id")
            .param("id", p.id)
            .update()
    }

    private companion object {
        /** EX-02: how long a technical reject may be retried (BRD, ADR-0047). */
        val RETRY_WINDOW: Duration = Duration.ofMinutes(30)

        /** payment-request-v1's channels (RP-07, ADR-0050). */
        val CHANNELS = setOf("pos_nfc_qr", "pos_push", "online")

        /** Only the token service mints ctr_ references; the FPID vault refuses them elsewhere. */
        fun railOf(sourceRef: String) = if (sourceRef.startsWith("ctr_")) "card" else "bank"

        val BANDS = setOf("LOW", "MEDIUM", "HIGH", "CRITICAL")
        private val ATTESTATIONS = setOf("passed", "failed", "not_available")

        /** States in which the bank has been sent the payment, so a pacs.028 can name it. */
        val INQUIRABLE = setOf(State.SENT, State.UNKNOWN, State.CREDITED, State.FINAL, State.REJECTED, State.REFUNDED)

        fun sha256(s: String): String = java.security.MessageDigest
            .getInstance("SHA-256")
            .digest(s.toByteArray())
            .joinToString("") { "%02x".format(it) }
        val DECLINE_CODES = setOf("RISK_CRITICAL", "LIMIT_EXCEEDED", "DEVICE_BLOCKED")
    }

    private fun keep(id: String, tenant: String, a: ApprovalProof, now: Instant) {
        jdbc
            .sql(
                "INSERT INTO payment_approvals (payment_id, tenant_id, approval_enc, attestation, created_at) VALUES (:id, :t, :a, :att, :now)",
            )
            .param("id", id)
            .param("t", tenant)
            .param("a", cipher.encrypt(a.approvalJws, id))
            .param("att", a.attestation)
            .param("now", Timestamp.from(now))
            .update()
    }

    private fun validate(h: Handoff) {
        fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
        if (!Regex("^pay_[0-9A-HJKMNP-TV-Z]{26}$").matches(h.paymentId)) bad("payment_id")
        if (!Regex("^rq_[0-9A-HJKMNP-TV-Z]{26}$").matches(h.requestId) ||
            h.requestId.substringAfter('_') != h.paymentId.substringAfter('_')
        ) {
            bad("request_id must share the payment's ULID")
        }
        if (!Money.isValidAmount(h.amount) || !Regex("^[A-Z]{3}$").matches(h.currency) || h.amount == "0.00") bad("amount or currency")
        if (h.sourceAccountRef.isBlank() || h.sourceAccountRef.length > 64) bad("source_account_ref")
        if (listOf(h.payerTenantId, h.merchantTenantId, h.merchantId, h.terminalId).any { it.isBlank() || it.length > 40 }) bad("ids")
        val c = creditors.find(h.merchantId) ?: throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "MERCHANT_UNKNOWN", "unknown merchant")
        if (c.tenantId != h.merchantTenantId) throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "MERCHANT_NOT_IN_TENANT", "merchant's bank")
        h.approval?.let { a ->
            if (a.approvalJws.length !in 1..8192 || a.attestation !in ATTESTATIONS) bad("approval")
        }
        h.risk?.let { r ->
            if (r.score !in 0..100 || r.band !in BANDS || r.modelVersion.isBlank() || r.modelVersion.length > 80) bad("risk")
            when (r.action) {
                "APPROVE" -> Unit
                "HOLD" -> if (r.holdUntil == null) bad("risk.hold_until")
                "DECLINE" -> if (r.declineCode !in DECLINE_CODES) bad("risk.decline_code")
                else -> bad("risk.action: a step-up is the phone's to answer, not the engine's")
            }
        }
    }
}
