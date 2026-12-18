package example.facepal.transactionengine.refunds

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.common.Money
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
import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.payments.EngineTimings
import example.facepal.transactionengine.payments.Payment
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.state.State
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** `POST /internal/v1/refunds` from the merchant API, which has checked who the merchant is. */
data class RefundRequest(
    val paymentId: String,
    val merchantId: String,
    val merchantTenantId: String,
    val amount: String,
    val currency: String,
    val reason: String? = null,
)

data class Refund(
    val id: String,
    val paymentId: String,
    val tenantId: String,
    val merchantTenantId: String,
    val amount: String,
    val currency: String,
    val status: String,
    val endToEndId: String,
    val reasonCode: String?,
    val submitAttempts: Int,
    val inquiries: Int,
)

/**
 * Refunds of credited payments (stage M, ADR-0017). A refund is its own transfer: the merchant's
 * bank sends the money back to the account it came from, named by the original end-to-end ID.
 * The payment moves to REFUNDED once refunds equal its amount; partial refunds leave it CREDITED.
 * Statuses: PENDING (not yet with the bank), SENT, COMPLETED, FAILED. The same rules as payments
 * apply: fixed idempotency keys, bank calls outside transactions, and an unanswered instruction
 * is cancelled, failing the refund only when the bank confirms it never moved the money.
 */
class Refunds(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val bank: BankConnector,
    private val payments: Payments,
    private val notifications: MerchantNotifications,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val callbackUrl: String,
    private val timings: EngineTimings = EngineTimings(),
) {
    private val log = LoggerFactory.getLogger(Refunds::class.java)

    /** [checker]: the bank user who approved a dashboard refund (RP-25); none for a merchant's own. */
    fun create(r: RefundRequest, key: String, fingerprint: String, checker: String? = null): StoredResponse {
        validate(r)
        return idempotency.execute("refund", key, r.merchantTenantId, fingerprint) {
            val p = payments.load(r.paymentId, lock = true)
            if (p == null || p.merchantId != r.merchantId || p.merchantTenantId != r.merchantTenantId) {
                throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            }
            if (p.status != State.CREDITED && p.status != State.FINAL) {
                throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_REFUNDABLE", "only a credited payment can be refunded")
            }
            val recallOpen =
                jdbc
                    .sql("SELECT count(*) FROM recalls WHERE payment_id = :id AND status = 'REQUESTED'")
                    .param("id", p.id)
                    .query(Int::class.java)
                    .single() > 0
            if (recallOpen) {
                // ADR-0047: the money may come back by the recall; a refund on top would return it twice.
                throw ApiProblem(HttpStatus.CONFLICT, "RECALL_OPEN", "a recall of this payment is still open")
            }
            if (r.currency != p.currency) throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "CURRENCY_MISMATCH", "the payment's currency")
            if (p.rail == "card") {
                // ADR-0025: a card refund is a refund authorisation at the acquirer, not built yet.
                throw ApiProblem(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "CARD_REFUND_NOT_SUPPORTED",
                    "card payments cannot be refunded through FacePal yet",
                )
            }
            val left = Money.of(p.amount, p.currency) - total(p.id, includePending = true)
            if (Money.of(r.amount, r.currency) > left) {
                throw ApiProblem(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "REFUND_EXCEEDS_PAYMENT",
                    "at most ${left.amount.toPlainString()} is left",
                )
            }
            val now = clock.instant()
            val id = Ids.new("rf", now)
            jdbc
                .sql(
                    """
                    INSERT INTO refunds (id, payment_id, tenant_id, merchant_tenant_id, amount, currency, reason, status, end_to_end_id,
                                         checker_sub, next_action_at, created_at, updated_at)
                    VALUES (:id, :payment, :tenant, :mt, :amount, :currency, :reason, 'PENDING', :e2e, :checker, :now, :now, :now)
                    """.trimIndent(),
                ).param("id", id)
                .param("payment", p.id)
                .param("tenant", p.tenantId)
                .param("mt", p.merchantTenantId)
                .param("amount", r.amount)
                .param("currency", r.currency)
                .param("reason", r.reason)
                .param("e2e", Ids.endToEndId(now))
                .param("checker", checker, java.sql.Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .update()
            val refund = load(id, lock = false)!!
            event(p, refund)
            notifications.enqueue(payments.fact(p, payments.lastSeq(p.id), "REFUND_CREATED", refund))
            log.info("refund created refund_id={} payment_id={}", id, p.id)
            StoredResponse(201, mapper.writeValueAsString(view(refund)))
        }
    }

    /** The bank's callback for a refund; repeats and late results change nothing. */
    /** [callerTenant]: the reporting bank, which must be the merchant's bank (the one instructed); null for the in-cell simulator. */
    fun bankResult(id: String, status: String, reasonCode: String?, callerTenant: String? = null) {
        if (status != "CREDITED" && status != "REJECTED") throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "status")
        tx.executeWithoutResult {
            val r =
                load(id, lock = true)?.takeIf { callerTenant == null || it.merchantTenantId == callerTenant }
                    ?: throw ApiProblem(HttpStatus.NOT_FOUND, "REFUND_NOT_FOUND", "no such refund")
            settle(r, BankAnswer(status, reasonCode))
        }
    }

    fun due(limit: Int = 50): List<String> = jdbc
        .sql("SELECT id FROM refunds WHERE next_action_at <= :now ORDER BY next_action_at LIMIT :limit")
        .param("now", Timestamp.from(clock.instant()))
        .param("limit", limit)
        .query(String::class.java)
        .list()

    private enum class Action { INSTRUCT, INQUIRE, CANCEL }

    /** Moves one refund on if its timer ran out; same shape as [Payments.drive]. */
    fun drive(id: String) {
        val planned: Triple<Refund, Action, String>? = tx.execute { plan(id) }
        val (r, action, original) = planned ?: return
        val answer =
            try {
                when (action) {
                    Action.INSTRUCT -> bank.instruct(r.merchantTenantId, instruction(r, original), "rfi-${r.id}")
                    Action.INQUIRE -> bank.inquire(r.merchantTenantId, r.id, "rfq-${r.id}-${r.inquiries + 1}")
                    Action.CANCEL -> bank.cancel(r.merchantTenantId, r.id, "rfc-${r.id}")
                }
            } catch (e: BankUnavailable) {
                log.warn("bank call failed refund_id={} action={} error={}", r.id, action, e.message)
                return
            }
        tx.executeWithoutResult {
            val current = load(id, lock = true) ?: return@executeWithoutResult
            when (action) {
                Action.INSTRUCT -> if (current.status == "PENDING") applyInstructionAnswer(current, answer)
                Action.INQUIRE -> if (current.status == "SENT") applyInquiryAnswer(current, answer)
                Action.CANCEL ->
                    if (current.status == "PENDING") {
                        if (answer.status == "CANCELLED" || answer.status == "UNKNOWN_INSTRUCTION") {
                            fail(current, "BANK_TIMEOUT")
                        } else {
                            applyInstructionAnswer(current, answer)
                        }
                    }
            }
        }
    }

    private fun plan(id: String): Triple<Refund, Action, String>? {
        val r =
            jdbc
                .sql("SELECT * FROM refunds WHERE id = :id AND next_action_at <= :now FOR UPDATE SKIP LOCKED")
                .param("id", id)
                .param("now", Timestamp.from(clock.instant()))
                .query { rs, _ -> row(rs) }
                .optional()
                .orElse(null) ?: return null
        val now = clock.instant()
        val original = payments.load(r.paymentId, lock = false)!!.endToEndId
        return when (r.status) {
            "PENDING" ->
                if (r.submitAttempts < timings.maxSubmitAttempts) {
                    update(r, next = now + timings.submitTimeout, attempts = r.submitAttempts + 1)
                    Triple(r, Action.INSTRUCT, original)
                } else {
                    update(r, next = now + timings.submitTimeout)
                    Triple(r, Action.CANCEL, original)
                }
            "SENT" ->
                if (r.inquiries < timings.inquiries.size) {
                    update(r, next = now + timings.submitTimeout)
                    Triple(r, Action.INQUIRE, original)
                } else {
                    // Three inquiries without an outcome: people take over (EX-01); a late
                    // result through the callback still settles the refund.
                    log.error("refund outcome unknown after inquiries refund_id={}", r.id)
                    update(r, next = null)
                    null
                }
            else -> {
                update(r, next = null)
                null
            }
        }
    }

    private fun applyInstructionAnswer(r: Refund, a: BankAnswer) {
        when (a.status) {
            "SENT" -> update(r, next = clock.instant() + timings.sentTimeout, status = "SENT")
            "CREDITED", "REJECTED" -> settle(r, a)
            "DECLINED", "STEP_UP_REQUIRED" -> fail(r, a.reasonCode ?: "BANK_DECLINED")
            else -> log.warn("unexpected refund answer refund_id={} status={}", r.id, a.status)
        }
    }

    private fun applyInquiryAnswer(r: Refund, a: BankAnswer) {
        if (a.status == "CREDITED" || a.status == "REJECTED") return settle(r, a)
        val next = clock.instant() + Duration.ofSeconds(20)
        update(r, next = next, inquiries = r.inquiries + 1)
    }

    /** CREDITED completes the refund (and the payment once fully refunded); REJECTED fails it. */
    private fun settle(r: Refund, a: BankAnswer) {
        if (r.status == "COMPLETED" || r.status == "FAILED") return // a repeat or a late copy
        if (a.status == "REJECTED") return fail(r, a.reasonCode ?: "RJCT")
        update(r, next = null, status = "COMPLETED")
        val p = payments.load(r.paymentId, lock = true)!!
        val refunded = total(p.id, includePending = false)
        if (refunded.compareTo(Money.of(p.amount, p.currency)) == 0 && (p.status == State.CREDITED || p.status == State.FINAL)) {
            payments.refunded(p)
        }
        log.info("refund completed refund_id={} payment_id={}", r.id, r.paymentId)
    }

    private fun fail(r: Refund, reason: String) {
        update(r, next = null, status = "FAILED", reason = reason)
        log.info("refund failed refund_id={} reason={}", r.id, reason)
    }

    /** Sum of refunds that took or may take money: COMPLETED, plus PENDING and SENT if asked. */
    private fun total(paymentId: String, includePending: Boolean): Money {
        val statuses = if (includePending) listOf("PENDING", "SENT", "COMPLETED") else listOf("COMPLETED")
        val p = payments.load(paymentId, lock = false)!!
        return jdbc
            .sql("SELECT amount FROM refunds WHERE payment_id = :id AND status IN (:statuses)")
            .param("id", paymentId)
            .param("statuses", statuses)
            .query(String::class.java)
            .list()
            .fold(Money.zero(p.currency)) { acc, a -> acc + Money.of(a, p.currency) }
    }

    private fun instruction(r: Refund, originalEndToEndId: String) = BankInstruction(
        paymentId = r.id,
        endToEndId = r.endToEndId,
        amount = r.amount,
        currency = r.currency,
        stepUpConfirmed = false,
        callbackUrl = callbackUrl,
        originalEndToEndId = originalEndToEndId,
    )

    private fun update(
        r: Refund,
        next: Instant?,
        status: String? = null,
        attempts: Int? = null,
        inquiries: Int? = null,
        reason: String? = null,
    ) {
        jdbc
            .sql(
                """
                UPDATE refunds SET next_action_at = :next, status = COALESCE(:status, status),
                       submit_attempts = COALESCE(:attempts, submit_attempts), inquiries = COALESCE(:inquiries, inquiries),
                       reason_code = COALESCE(:reason, reason_code), updated_at = :now
                WHERE id = :id
                """.trimIndent(),
            ).param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("status", status, java.sql.Types.VARCHAR)
            .param("attempts", attempts, java.sql.Types.INTEGER)
            .param("inquiries", inquiries, java.sql.Types.INTEGER)
            .param("reason", reason, java.sql.Types.VARCHAR)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", r.id)
            .update()
    }

    /** `refund.created` on facepal.recall_refund.v1: IDs and amounts only. */
    private fun event(p: Payment, r: Refund) {
        val payload =
            mapOf(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to p.tenantId,
                "traceparent" to TraceHolder.get(),
                "type" to "REFUND_CREATED",
                "payment_id" to p.id,
                "end_to_end_id" to r.endToEndId,
                "station" to "merchant",
                "duration_ms" to null,
                "amount" to r.amount,
                "currency" to r.currency,
                "recall_id" to null,
                "refund_id" to r.id,
                "reason_code" to null,
                "answer_code" to null,
            )
        outbox.write(
            OutboxEvent(
                "facepal.recall_refund.v1",
                p.tenantId,
                p.id,
                "REFUND_CREATED",
                mapper.writeValueAsString(payload),
                TraceHolder.get(),
            ),
        )
    }

    internal fun load(id: String, lock: Boolean): Refund? = jdbc
        .sql("SELECT * FROM refunds WHERE id = :id" + if (lock) " FOR UPDATE" else "")
        .param("id", id)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun row(rs: ResultSet) = Refund(
        id = rs.getString("id"),
        paymentId = rs.getString("payment_id"),
        tenantId = rs.getString("tenant_id"),
        merchantTenantId = rs.getString("merchant_tenant_id"),
        amount = rs.getString("amount"),
        currency = rs.getString("currency"),
        status = rs.getString("status"),
        endToEndId = rs.getString("end_to_end_id"),
        reasonCode = rs.getString("reason_code"),
        submitAttempts = rs.getInt("submit_attempts"),
        inquiries = rs.getInt("inquiries"),
    )

    private fun validate(r: RefundRequest) {
        fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
        if (!Regex("^pay_[0-9A-HJKMNP-TV-Z]{26}$").matches(r.paymentId)) bad("payment_id")
        if (!Money.isValidAmount(r.amount) || BigDecimal(r.amount).signum() <= 0) bad("amount must be a positive decimal string")
        if (!Regex("^[A-Z]{3}$").matches(r.currency)) bad("currency")
        if ((r.reason?.length ?: 0) > 140) bad("reason is at most 140 characters")
        if (listOf(r.merchantId, r.merchantTenantId).any { it.isBlank() || it.length > 40 }) bad("ids")
    }

    companion object {
        /** merchant-v1 refund status: SENT is still PENDING to the merchant. */
        fun publicStatus(status: String) = if (status == "SENT") "PENDING" else status

        fun view(r: Refund): Map<String, Any?> = linkedMapOf(
            "id" to r.id,
            "payment_id" to r.paymentId,
            "status" to publicStatus(r.status),
            "amount" to r.amount,
            "currency" to r.currency,
        )
    }
}
