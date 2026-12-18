package example.facepal.transactionengine.recalls

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.transactionengine.bank.BankAnswer
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.BankUnavailable
import example.facepal.transactionengine.payments.Payment
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.state.State
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class Recall(
    val id: String,
    val paymentId: String,
    val tenantId: String,
    val reasonCode: String,
    val status: String,
    val answerCode: String?,
    val attempts: Int,
    val requestedAt: Instant,
    val answeredAt: Instant?,
)

/**
 * Recalls the bank's dashboard asks for (RS-06, BR-05, ADR-0047). The payer's bank sends iBURAQ a
 * camt.056 for a credited transfer, within 3 days of crediting, and FacePal asks it again with the
 * same key (`rcl-<recall>`) until it has the camt.029 answer: after 1, 5 and 15 minutes, then
 * hourly, for at most 7 days. ACCEPTED means the creditor bank returned the money, so the payment
 * is REFUNDED. Statuses: REQUESTED, ACCEPTED, REJECTED (refused, or declined by the payer's bank,
 * with its reason) and EXPIRED. As for payments, bank calls run outside transactions and an answer
 * is applied only while the recall is still REQUESTED.
 */
class Recalls(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val bank: BankConnector,
    private val payments: Payments,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Recalls::class.java)

    /** gateway-v1 `requestRecall`, approved by [maker] and [checker] (maker-checker in the BFF). */
    fun request(
        paymentId: String,
        tenant: String,
        reasonCode: String,
        maker: String,
        checker: String,
        key: String,
        fingerprint: String,
    ): StoredResponse {
        if (reasonCode !in REASONS) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "reason_code is one of $REASONS")
        return idempotency.execute("recall", key, tenant, fingerprint) {
            val p = payments.load(paymentId, lock = true)?.takeIf { it.tenantId == tenant }
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
            if (p.rail == "card") {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "CARD_RECALL_NOT_SUPPORTED", "card payments cannot be recalled")
            }
            val until = recallUntil(p.id)
            if ((p.status != State.CREDITED && p.status != State.FINAL) || until == null) {
                throw ApiProblem(HttpStatus.CONFLICT, "PAYMENT_NOT_RECALLABLE", "only a credited payment can be recalled")
            }
            val now = clock.instant()
            if (!now.isBefore(until)) {
                throw ApiProblem(HttpStatus.CONFLICT, "RECALL_WINDOW_PASSED", "the 3-day recall window has passed; request a refund")
            }
            if (count("SELECT count(*) FROM recalls WHERE payment_id = :id AND status = 'REQUESTED'", p.id) > 0) {
                throw ApiProblem(HttpStatus.CONFLICT, "RECALL_EXISTS", "a recall of this payment is still open")
            }
            if (count("SELECT count(*) FROM refunds WHERE payment_id = :id AND status IN ('PENDING', 'SENT')", p.id) > 0) {
                throw ApiProblem(HttpStatus.CONFLICT, "REFUND_IN_PROGRESS", "a refund of this payment is still on its way")
            }
            val id = Ids.new("rc", now)
            jdbc
                .sql(
                    """
                    INSERT INTO recalls (id, payment_id, tenant_id, reason_code, status, maker_sub, checker_sub, next_action_at,
                                         requested_at, updated_at)
                    VALUES (:id, :payment, :tenant, :reason, 'REQUESTED', :maker, :checker, :now, :now, :now)
                    """.trimIndent(),
                ).param("id", id)
                .param("payment", p.id)
                .param("tenant", p.tenantId)
                .param("reason", reasonCode)
                .param("maker", maker)
                .param("checker", checker)
                .param("now", Timestamp.from(now))
                .update()
            val r = load(id, lock = false)!!
            event(p, r, "RECALL_REQUESTED", answerCode = null)
            log.info("recall requested recall_id={} payment_id={} reason={}", id, p.id, reasonCode)
            StoredResponse(201, mapper.writeValueAsString(view(r)))
        }
    }

    /** gateway-v1 `getRecall`, for the payer's bank only. */
    fun get(id: String, tenant: String): Map<String, Any?> = load(id, lock = false)?.takeIf { it.tenantId == tenant }?.let(::view)
        ?: throw ApiProblem(HttpStatus.NOT_FOUND, "RECALL_NOT_FOUND", "no such recall")

    /** A payment's recalls, newest first (PaymentDetail). */
    fun forPayment(paymentId: String, limit: Int = 20): List<Map<String, Any?>> = jdbc
        .sql("SELECT * FROM recalls WHERE payment_id = :id ORDER BY requested_at DESC, id DESC LIMIT :limit")
        .param("id", paymentId)
        .param("limit", limit)
        .query { rs, _ -> row(rs) }
        .list()
        .map(::view)

    /** BR-05: the end of the 3-day recall window, counted from crediting; null if never credited. */
    fun recallUntil(paymentId: String): Instant? = jdbc
        .sql("SELECT min(at) FROM payment_transitions WHERE payment_id = :id AND to_status = 'CREDITED'")
        .param("id", paymentId)
        .query { rs, _ -> rs.getTimestamp(1)?.toInstant() }
        .optional()
        .orElse(null)
        ?.plus(WINDOW)

    fun due(limit: Int = 50): List<String> = jdbc
        .sql("SELECT id FROM recalls WHERE next_action_at <= :now ORDER BY next_action_at LIMIT :limit")
        .param("now", Timestamp.from(clock.instant()))
        .param("limit", limit)
        .query(String::class.java)
        .list()

    /** Sends the recall, or asks again, if its timer ran out; same shape as [Payments.drive]. */
    fun drive(id: String) {
        val (r, original) = tx.execute { plan(id) } ?: return
        val answer =
            try {
                bank.recall(r.tenantId, r.paymentId, original, r.reasonCode, "rcl-${r.id}")
            } catch (e: BankUnavailable) {
                log.warn("bank call failed recall_id={} error={}", r.id, e.message)
                return
            }
        tx.executeWithoutResult {
            val current = load(id, lock = true) ?: return@executeWithoutResult
            if (current.status == "REQUESTED") apply(current, answer)
        }
    }

    private fun plan(id: String): Pair<Recall, String>? {
        val r =
            jdbc
                .sql("SELECT * FROM recalls WHERE id = :id AND next_action_at <= :now FOR UPDATE SKIP LOCKED")
                .param("id", id)
                .param("now", Timestamp.from(clock.instant()))
                .query { rs, _ -> row(rs) }
                .optional()
                .orElse(null) ?: return null
        val now = clock.instant()
        val expires = r.requestedAt + LIFETIME
        if (r.status != "REQUESTED") {
            schedule(r, next = null)
            return null
        }
        if (!now.isBefore(expires)) {
            answer(r, "EXPIRED", null)
            return null
        }
        // The next ask is set before this one is made, so a replica that dies mid-call is followed up.
        val next = (now + delay(r.attempts)).let { if (it.isAfter(expires)) expires else it }
        schedule(r, next = next, attempts = r.attempts + 1)
        return r to payments.load(r.paymentId, lock = false)!!.endToEndId
    }

    private fun apply(r: Recall, a: BankAnswer) {
        when (a.status) {
            "SENT" -> Unit // no camt.029 yet; the timer asks again
            "ACCEPTED" -> {
                answer(r, "ACCEPTED", null)
                val p = payments.load(r.paymentId, lock = true)!!
                if (p.status == State.CREDITED || p.status == State.FINAL) payments.refunded(p)
            }
            "REJECTED", "DECLINED" -> answer(r, "REJECTED", a.reasonCode ?: a.status)
            "UNKNOWN_INSTRUCTION" -> answer(r, "REJECTED", "UNKNOWN_INSTRUCTION")
            else -> log.warn("unexpected recall answer recall_id={} status={}", r.id, a.status)
        }
    }

    private fun answer(r: Recall, status: String, code: String?) {
        val now = clock.instant()
        jdbc
            .sql(
                """
                UPDATE recalls SET status = :status, answer_code = :code, answered_at = :now, next_action_at = NULL, updated_at = :now
                WHERE id = :id
                """.trimIndent(),
            ).param("status", status)
            .param("code", code, java.sql.Types.VARCHAR)
            .param("now", Timestamp.from(now))
            .param("id", r.id)
            .update()
        val p = payments.load(r.paymentId, lock = false)!!
        // camt.029: ACCR or RJCR; DECLINED when the payer's bank would not send it, EXPIRED without an answer.
        val camt029 =
            when {
                status == "ACCEPTED" -> "ACCR"
                status == "EXPIRED" -> "EXPIRED"
                code == "NARR" || code == "UNKNOWN_INSTRUCTION" -> "DECLINED"
                else -> "RJCR"
            }
        event(p, r, "RECALL_ANSWERED", camt029)
        log.info("recall answered recall_id={} payment_id={} status={} code={}", r.id, r.paymentId, status, code)
    }

    private fun schedule(r: Recall, next: Instant?, attempts: Int? = null) {
        jdbc
            .sql(
                """
                UPDATE recalls SET next_action_at = :next, attempts = COALESCE(:attempts, attempts), updated_at = :now WHERE id = :id
                """.trimIndent(),
            ).param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("attempts", attempts, java.sql.Types.INTEGER)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", r.id)
            .update()
    }

    /** `recall.requested` and `recall.answered` on facepal.recall_refund.v1: IDs, amounts and codes only. */
    private fun event(p: Payment, r: Recall, type: String, answerCode: String?) {
        val payload =
            mapOf(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to p.tenantId,
                "traceparent" to TraceHolder.get(),
                "type" to type,
                "payment_id" to p.id,
                "end_to_end_id" to p.endToEndId,
                "station" to "bank",
                "duration_ms" to null,
                "amount" to p.amount,
                "currency" to p.currency,
                "recall_id" to r.id,
                "refund_id" to null,
                "reason_code" to r.reasonCode,
                "answer_code" to answerCode,
            )
        outbox.write(OutboxEvent("facepal.recall_refund.v1", p.tenantId, p.id, type, mapper.writeValueAsString(payload), TraceHolder.get()))
    }

    private fun count(sql: String, paymentId: String): Int = jdbc.sql(sql).param("id", paymentId).query(Int::class.java).single()

    private fun load(id: String, lock: Boolean): Recall? = jdbc
        .sql("SELECT * FROM recalls WHERE id = :id" + if (lock) " FOR UPDATE" else "")
        .param("id", id)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun row(rs: ResultSet) = Recall(
        id = rs.getString("id"),
        paymentId = rs.getString("payment_id"),
        tenantId = rs.getString("tenant_id"),
        reasonCode = rs.getString("reason_code"),
        status = rs.getString("status"),
        answerCode = rs.getString("answer_code"),
        attempts = rs.getInt("attempts"),
        requestedAt = rs.getTimestamp("requested_at").toInstant(),
        answeredAt = rs.getTimestamp("answered_at")?.toInstant(),
    )

    companion object {
        val REASONS = listOf("DUPL", "FRAD", "TECH", "CUST", "AM09")

        /** BR-05: a credited transfer can be recalled for 3 days. */
        val WINDOW: Duration = Duration.ofDays(3)

        /** How long FacePal waits for a camt.029 before the recall is EXPIRED. */
        val LIFETIME: Duration = Duration.ofDays(7)

        /** Before ask number [attempts] + 2: 1, 5 and 15 minutes, then hourly. */
        fun delay(attempts: Int): Duration = when (attempts) {
            0 -> Duration.ofMinutes(1)
            1 -> Duration.ofMinutes(5)
            2 -> Duration.ofMinutes(15)
            else -> Duration.ofHours(1)
        }

        /** gateway-v1 `Recall`. */
        fun view(r: Recall): Map<String, Any?> = linkedMapOf(
            "id" to r.id,
            "payment_id" to r.paymentId,
            "status" to r.status,
            "reason_code" to r.reasonCode,
            "answer_code" to r.answerCode,
            "requested_at" to r.requestedAt.toString(),
            "answered_at" to r.answeredAt?.toString(),
        )
    }
}
