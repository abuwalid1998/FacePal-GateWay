package example.facepal.merchantapi.payments

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Money
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.downstream.Answer
import example.facepal.merchantapi.downstream.EngineService
import example.facepal.merchantapi.downstream.PaymentRequestService
import example.facepal.merchantapi.registry.Caller
import example.facepal.merchantapi.registry.Merchant
import example.facepal.merchantapi.registry.Registry
import example.facepal.merchantapi.webhooks.Webhooks
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** merchant-v1 CreateRequest. */
data class MerchantCreate(
    val terminalId: String,
    val amount: String,
    val currency: String,
    val orderReference: String? = null,
    val channel: String? = null,
    val payerAlias: String? = null,
)

/** merchant-v1 refund body. */
data class RefundCreate(val paymentId: String, val amount: String, val currency: String, val reason: String? = null)

/** A fact from the transaction engine (`POST /internal/v1/payment-events`, ADR-0017). */
data class PaymentFact(
    val id: String,
    val kind: String,
    val paymentId: String,
    val requestId: String,
    val merchantId: String,
    val merchantTenantId: String,
    val seq: Int,
    val status: String,
    val posResult: String,
    val reasonCode: String? = null,
    val endToEndId: String? = null,
    val amount: String,
    val currency: String,
    val orderReference: String? = null,
    val occurredAt: String,
    val refundId: String? = null,
    val refundAmount: String? = null,
    val refundStatus: String? = null,
    /** FacePal's fee, on FINAL only (ADR-0036); passed on in the payment.final webhook. */
    val fee: String? = null,
)

data class RequestRow(
    val requestId: String,
    val paymentId: String,
    val merchantId: String,
    val terminalId: String,
    val amount: String,
    val currency: String,
    val orderReference: String?,
    val expiresAt: Instant,
    val status: String,
    val posResult: String,
    val endToEndId: String?,
)

/**
 * Wakes long-polls in this process when a request changes. Another replica's change is seen
 * at the next database check (at most [CHECK] later).
 */
class Signals {
    private val waiting = ConcurrentHashMap<String, CompletableFuture<Unit>>()

    fun await(id: String, maxWait: Duration) {
        try {
            waiting.computeIfAbsent(id) { CompletableFuture() }.get(maxWait.toMillis(), TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            // checked again by the caller
        }
    }

    /** Signals once the current transaction has committed (or now, outside one). */
    fun afterCommit(id: String) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) return signal(id)
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = signal(id)
            },
        )
    }

    private fun signal(id: String) {
        waiting.remove(id)?.complete(Unit)
    }

    companion object {
        val CHECK: Duration = Duration.ofSeconds(1)
    }
}

/**
 * The merchant API's payments (M.1, M.2): creates requests through the payment request service
 * in the merchant's bank, follows them with the engine's facts, cancels before approval and
 * refunds after credit. Every write is idempotent per merchant and key; the key passed on to the
 * next service is derived from it, so a retry there is a retry too.
 */
class MerchantPayments(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val idempotency: IdempotentResponses,
    private val registry: Registry,
    private val webhooks: Webhooks,
    private val requests: PaymentRequestService,
    private val engine: EngineService,
    private val signals: Signals,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(MerchantPayments::class.java)

    fun create(c: Caller, key: String, body: MerchantCreate, fingerprint: String): StoredResponse {
        val m = c.merchant
        return idempotency.execute("create", scoped(m, key), m.tenantId, fingerprint) {
            val t = registry.terminal(body.terminalId)
            if (t == null ||
                t.merchantId != m.id
            ) {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TERMINAL_UNKNOWN", "not your terminal")
            }
            if (t.status != "ACTIVE") throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TERMINAL_SUSPENDED", "the terminal is suspended")
            if (c.terminalId != null && c.terminalId != t.id) {
                throw ApiProblem(HttpStatus.FORBIDDEN, "TERMINAL_MISMATCH", "a terminal creates requests for itself only")
            }
            val answer =
                requests.create(
                    m.tenantId,
                    downstreamKey(m, key),
                    mapOf(
                        "merchant_id" to m.id,
                        "terminal_id" to t.id,
                        "amount" to body.amount,
                        "currency" to body.currency,
                        "order_reference" to body.orderReference,
                        "channel" to body.channel,
                        "payer_alias" to body.payerAlias,
                    ).filterValues { it != null },
                )
            if (answer.status != 201) throw passOn(answer)
            val r = mapper.readTree(answer.body)
            val now = Timestamp.from(clock.instant())
            jdbc
                .sql(
                    """
                    INSERT INTO merchant_requests (request_id, payment_id, merchant_id, terminal_id, amount, currency, order_reference,
                                                   expires_at, status, pos_result, created_at, updated_at)
                    VALUES (:rq, :pay, :m, :t, :amount, :currency, :order, :expires, :status, 'WAITING', :now, :now)
                    ON CONFLICT (request_id) DO NOTHING
                    """.trimIndent(),
                ).param("rq", r.text("id"))
                .param("pay", r.text("payment_id"))
                .param("m", m.id)
                .param("t", t.id)
                .param("amount", r.text("amount"))
                .param("currency", r.text("currency"))
                .param("order", r.path("order_reference").textValue())
                .param("expires", Timestamp.from(Instant.parse(r.text("expires_at"))))
                .param("status", r.text("status"))
                .param("now", now)
                .update()
            log.info("request created request_id={} merchant_id={} terminal_id={}", r.text("id"), m.id, t.id)
            StoredResponse(201, mapper.writeValueAsString(requestView(r)))
        }
    }

    /**
     * Long-poll (M.2): answers as soon as the POS has something to show, or after [waitSeconds]
     * with the current state. Wakes on the engine's facts; checks the database every second.
     */
    fun result(c: Caller, requestId: String, waitSeconds: Int): Map<String, Any?> {
        if (waitSeconds !in 0..30) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "wait is 0 to 30 seconds")
        val deadline = System.nanoTime() + Duration.ofSeconds(waitSeconds.toLong()).toNanos()
        while (true) {
            val row = settleExpiry(owned(c, requestId))
            val left = Duration.ofNanos(deadline - System.nanoTime())
            if (row.posResult !in OPEN || left.isNegative || left.isZero) return resultView(row)
            signals.await(requestId, minOf(left, Signals.CHECK))
        }
    }

    fun cancel(c: Caller, requestId: String, key: String, fingerprint: String): StoredResponse {
        val m = c.merchant
        return idempotency.execute("cancel", scoped(m, key), m.tenantId, fingerprint) {
            val row = owned(c, requestId)
            val answer = requests.cancel(m.tenantId, requestId, downstreamKey(m, key))
            if (answer.status != 200) throw passOn(answer)
            if (close(row, "CANCELLED")) webhooks.enqueue(m, "payment.cancelled", row.paymentId, fields(row, "CANCELLED"))
            StoredResponse(200, mapper.writeValueAsString(resultView(owned(c, requestId))))
        }
    }

    fun refund(c: Caller, key: String, body: RefundCreate, fingerprint: String): StoredResponse {
        val m = c.merchant
        if ((body.reason?.length ?: 0) >
            140
        ) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "reason is at most 140 characters")
        }
        if (!Money.isValidAmount(body.amount)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "amount")
        return idempotency.execute("refund", scoped(m, key), m.tenantId, fingerprint) {
            // A terminal refunds only its own payments; the engine checks the merchant itself.
            if (c.terminalId != null) {
                val row = byPayment(body.paymentId)
                if (row == null || row.merchantId != m.id || row.terminalId != c.terminalId) {
                    throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
                }
            }
            val answer =
                engine.refund(
                    downstreamKey(m, key),
                    mapOf(
                        "payment_id" to body.paymentId,
                        "merchant_id" to m.id,
                        "merchant_tenant_id" to m.tenantId,
                        "amount" to body.amount,
                        "currency" to body.currency,
                        "reason" to body.reason,
                    ).filterValues { it != null },
                )
            if (answer.status != 201) throw passOn(answer)
            StoredResponse(201, answer.body)
        }
    }

    /**
     * A fact from the engine: applied once (by fact ID) and only if newer than what is known
     * (by transition number); the webhooks it means are queued in the same transaction.
     */
    fun intake(f: PaymentFact) {
        tx.executeWithoutResult {
            val fresh =
                jdbc
                    .sql("INSERT INTO payment_facts (id, payment_id, received_at) VALUES (:id, :p, :now) ON CONFLICT DO NOTHING")
                    .param("id", f.id)
                    .param("p", f.paymentId)
                    .param("now", Timestamp.from(clock.instant()))
                    .update() == 1
            if (!fresh) return@executeWithoutResult
            val m = registry.merchant(f.merchantId)
            if (m == null || m.tenantId != f.merchantTenantId) {
                log.warn("fact for a merchant not registered here payment_id={}", f.paymentId)
                return@executeWithoutResult
            }
            val common =
                mapOf(
                    "request_id" to f.requestId,
                    "order_reference" to f.orderReference,
                    "end_to_end_id" to f.endToEndId,
                )
            when (f.kind) {
                "PAYMENT_STATUS" -> {
                    jdbc
                        .sql(
                            """
                            UPDATE merchant_requests SET status = :status, pos_result = :pos, reason_code = :reason,
                                   end_to_end_id = :e2e, seq = :seq, updated_at = :now
                            WHERE request_id = :rq AND seq < :seq
                            """.trimIndent(),
                        ).param("status", f.status)
                        .param("pos", f.posResult)
                        .param("reason", f.reasonCode)
                        .param("e2e", f.endToEndId)
                        .param("seq", f.seq)
                        .param("now", Timestamp.from(clock.instant()))
                        .param("rq", f.requestId)
                        .update()
                    STATUS_WEBHOOKS[f.status]?.let {
                        webhooks.enqueue(
                            m,
                            it,
                            f.paymentId,
                            common + mapOf("status" to f.status, "amount" to f.amount, "currency" to f.currency) +
                                (if (it == "payment.final" && f.fee != null) mapOf("fee" to f.fee) else emptyMap()),
                        )
                    }
                }
                "REFUND_CREATED" -> {
                    // ME-02 (ADR-0044): the bank's Merchants module lists the merchant's refunds.
                    if (f.refundId != null && f.refundAmount != null) {
                        jdbc
                            .sql(
                                """
                                INSERT INTO merchant_refunds (refund_id, payment_id, merchant_id, amount, currency, status, created_at)
                                VALUES (:id, :pay, :m, :amount, :currency, :status, :at) ON CONFLICT (refund_id) DO NOTHING
                                """.trimIndent(),
                            ).param("id", f.refundId)
                            .param("pay", f.paymentId)
                            .param("m", m.id)
                            .param("amount", f.refundAmount)
                            .param("currency", f.currency)
                            .param("status", f.refundStatus)
                            .param("at", Timestamp.from(runCatching { Instant.parse(f.occurredAt) }.getOrDefault(clock.instant())))
                            .update()
                    }
                    webhooks.enqueue(
                        m,
                        "refund.created",
                        f.paymentId,
                        common +
                            mapOf("status" to f.status, "refund_id" to f.refundId, "amount" to f.refundAmount, "currency" to f.currency),
                    )
                }
                else -> log.warn("unknown fact kind={} payment_id={}", f.kind, f.paymentId)
            }
            signals.afterCommit(f.requestId)
        }
    }

    /**
     * ME-03 (ADR-0044): a suspended merchant's waiting requests are cancelled at the payment
     * request service, so nobody can approve them, and the merchant hears `payment.cancelled`.
     * A request the service cannot cancel now is tried again by the next sweep.
     */
    fun cancelWaiting(m: Merchant, suspensionId: String): Int {
        val waiting =
            jdbc
                .sql("SELECT * FROM merchant_requests WHERE merchant_id = :m AND pos_result = 'WAITING' ORDER BY created_at")
                .param("m", m.id)
                .query { rs, _ -> row(rs) }
                .list()
        var cancelled = 0
        for (row in waiting) {
            val answer =
                try {
                    requests.cancel(m.tenantId, row.requestId, "susp:$suspensionId:${row.requestId}")
                } catch (e: Exception) {
                    log.warn("cancel for suspension failed request_id={} error={}", row.requestId, e.javaClass.simpleName)
                    continue
                }
            if (answer.status != 200) {
                log.warn("cancel for suspension refused request_id={} status={}", row.requestId, answer.status)
                continue
            }
            tx.executeWithoutResult {
                if (close(row, "CANCELLED")) {
                    webhooks.enqueue(m, "payment.cancelled", row.paymentId, fields(row, "CANCELLED"))
                    cancelled++
                }
            }
        }
        return cancelled
    }

    /** The sweep for [cancelWaiting]: waiting requests of merchants suspended meanwhile. */
    fun cancelForSuspendedMerchants() {
        val suspended =
            jdbc
                .sql(
                    """
                    SELECT DISTINCT s.merchant_id, s.id FROM merchant_suspensions s
                    JOIN merchant_requests r ON r.merchant_id = s.merchant_id AND r.pos_result = 'WAITING'
                    WHERE s.lifted_at IS NULL
                    """.trimIndent(),
                ).query { rs, _ -> rs.getString(1) to rs.getString(2) }
                .list()
        for ((merchantId, suspensionId) in suspended) registry.merchant(merchantId)?.let { cancelWaiting(it, suspensionId) }
    }

    /** Requests nobody approved: expired by the payment request service (checked once due). */
    fun sweepExpired(limit: Int = 50) {
        val ids =
            jdbc
                .sql(
                    "SELECT request_id FROM merchant_requests WHERE pos_result = 'WAITING' AND expires_at < :t ORDER BY expires_at LIMIT :l",
                )
                .param("t", Timestamp.from(clock.instant() - GRACE))
                .param("l", limit)
                .query(String::class.java)
                .list()
        for (id in ids) load(id)?.let { settleExpiry(it) }
    }

    /**
     * After its 120 s a waiting request is asked about once: expired (webhook payment.expired),
     * cancelled by the bank (payment.cancelled), or approved meanwhile (PENDING until the
     * engine's facts arrive).
     */
    private fun settleExpiry(row: RequestRow): RequestRow {
        if (row.posResult != "WAITING" || !clock.instant().isAfter(row.expiresAt)) return row
        val answer = requests.get(row.requestId)
        val status =
            when {
                answer.status == 410 -> "EXPIRED"
                answer.status == 200 -> mapper.readTree(answer.body).path("status").asText()
                else -> return row
            }
        tx.executeWithoutResult {
            val m = registry.merchant(row.merchantId)!!
            when (status) {
                "EXPIRED", "CANCELLED" ->
                    if (close(row, status)) webhooks.enqueue(m, "payment.${status.lowercase()}", row.paymentId, fields(row, status))
                "CREATED" -> Unit // still inside the request's clock skew
                else ->
                    jdbc
                        .sql(
                            "UPDATE merchant_requests SET status = :s, pos_result = 'PENDING', updated_at = :now " +
                                "WHERE request_id = :rq AND pos_result = 'WAITING'",
                        )
                        .param("s", status)
                        .param("now", Timestamp.from(clock.instant()))
                        .param("rq", row.requestId)
                        .update()
            }
        }
        return load(row.requestId)!!
    }

    /** Moves a waiting request to [status]; false if it was no longer waiting. */
    private fun close(row: RequestRow, status: String): Boolean {
        val changed =
            jdbc
                .sql(
                    "UPDATE merchant_requests SET status = :s, pos_result = :s, updated_at = :now WHERE request_id = :rq AND pos_result = 'WAITING'",
                ).param("s", status)
                .param("now", Timestamp.from(clock.instant()))
                .param("rq", row.requestId)
                .update() == 1
        if (changed) signals.afterCommit(row.requestId)
        return changed
    }

    private fun fields(row: RequestRow, status: String) = mapOf(
        "request_id" to row.requestId,
        "order_reference" to row.orderReference,
        "status" to status,
        "amount" to row.amount,
        "currency" to row.currency,
    )

    /** The request if [c] may see it: its merchant's, and for a terminal its own. 404 otherwise. */
    private fun owned(c: Caller, requestId: String): RequestRow {
        if (!REQUEST_ID.matches(requestId)) throw ApiProblem(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND", "no such payment request")
        val row = load(requestId)
        if (row == null || row.merchantId != c.merchant.id || (c.terminalId != null && row.terminalId != c.terminalId)) {
            throw ApiProblem(HttpStatus.NOT_FOUND, "REQUEST_NOT_FOUND", "no such payment request")
        }
        return row
    }

    private fun load(requestId: String): RequestRow? = jdbc
        .sql("SELECT * FROM merchant_requests WHERE request_id = :rq")
        .param("rq", requestId)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun byPayment(paymentId: String): RequestRow? = jdbc
        .sql("SELECT * FROM merchant_requests WHERE payment_id = :p")
        .param("p", paymentId)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun row(rs: ResultSet) = RequestRow(
        requestId = rs.getString("request_id"),
        paymentId = rs.getString("payment_id"),
        merchantId = rs.getString("merchant_id"),
        terminalId = rs.getString("terminal_id"),
        amount = rs.getString("amount"),
        currency = rs.getString("currency"),
        orderReference = rs.getString("order_reference"),
        expiresAt = rs.getTimestamp("expires_at").toInstant(),
        status = rs.getString("status"),
        posResult = rs.getString("pos_result"),
        endToEndId = rs.getString("end_to_end_id"),
    )

    /** A problem from the next service, passed on with its status and code. */
    private fun passOn(a: Answer): ApiProblem {
        val p = runCatching { mapper.readTree(a.body) }.getOrNull()
        val status = HttpStatus.resolve(a.status) ?: HttpStatus.BAD_GATEWAY
        return ApiProblem(status, p?.path("code")?.asText("UPSTREAM_ERROR") ?: "UPSTREAM_ERROR", p?.path("detail")?.asText("") ?: "")
    }

    private fun JsonNode.text(field: String): String = path(field).asText()

    companion object {
        val OPEN = setOf("WAITING", "PENDING")
        val GRACE: Duration = Duration.ofSeconds(2)
        private val REQUEST_ID = Regex("^rq_[0-9A-HJKMNP-TV-Z]{26}$")

        /** Payment statuses the merchant hears about (merchant-v1 webhooks). */
        val STATUS_WEBHOOKS =
            mapOf(
                "CREDITED" to "merchant.credited",
                "FINAL" to "payment.final",
                "REJECTED" to "iburaq.rejected",
                "DECLINED" to "bank.rejected",
            )

        /** The merchant's key, scoped to the merchant; a long key is replaced by its SHA-256. */
        fun scoped(m: Merchant, key: String): String {
            val k =
                if (key.length <= 180) {
                    key
                } else {
                    "sha256:" +
                        java.security.MessageDigest
                            .getInstance("SHA-256")
                            .digest(key.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                }
            return "${m.id}:$k"
        }

        /** The key the next service sees: per merchant, so two merchants' keys never meet. */
        fun downstreamKey(m: Merchant, key: String) = "mer:" + scoped(m, key)

        fun requestView(r: JsonNode): Map<String, Any?> = linkedMapOf(
            "id" to r.path("id").asText(),
            "payment_id" to r.path("payment_id").asText(),
            "status" to r.path("status").asText(),
            "amount" to r.path("amount").asText(),
            "currency" to r.path("currency").asText(),
            "link_url" to r.path("link").path("url").asText(),
            "qr_payload" to r.path("qr_payload").asText(),
            "ndef_uri" to r.path("ndef_uri").textValue(),
            "expires_at" to r.path("expires_at").asText(),
        ).filterValues { it != null }

        fun resultView(r: RequestRow): Map<String, Any?> = linkedMapOf<String, Any?>(
            "request_id" to r.requestId,
            "payment_id" to r.paymentId,
            "status" to r.status,
            "pos_result" to r.posResult,
            "end_to_end_id" to r.endToEndId,
            "amount" to r.amount,
            "currency" to r.currency,
            "order_reference" to r.orderReference,
        ).filterValues { it != null }
    }
}
