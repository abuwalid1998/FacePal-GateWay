package example.facepal.merchantapi.webhooks

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.merchantapi.registry.Merchant
import example.facepal.merchantapi.registry.Registry
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/**
 * Merchant webhooks (M.3, design 4.11), handed to the notification service (stage N, ADR-0018),
 * which holds the endpoint and its secret, signs, retries and records. [enqueue] runs in the
 * transaction that learned the fact and fixes the event body; [deliver] hands it over with the
 * event ID as Idempotency-Key and retries until the notification service has it.
 */
class Webhooks(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val registry: Registry,
    private val notifications: NotificationService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Webhooks::class.java)

    /** Queues [type] for [merchant] if it has a webhook endpoint. */
    fun enqueue(merchant: Merchant, type: String, paymentId: String, fields: Map<String, Any?>) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "webhooks are queued with the fact" }
        if (merchant.webhookUrl == null) return
        val now = clock.instant()
        val id = Ids.new("evt", now)
        val body =
            linkedMapOf<String, Any?>("id" to id, "type" to type, "occurred_at" to now.toString(), "payment_id" to paymentId)
                .plus(fields)
                .filterValues { it != null }
        jdbc
            .sql(
                """
                INSERT INTO webhook_deliveries (id, merchant_id, event_type, payment_id, body, status, next_attempt_at, created_at)
                VALUES (:id, :m, :type, :payment, :body, 'PENDING', :now, :now)
                """.trimIndent(),
            ).param("id", id)
            .param("m", merchant.id)
            .param("type", type)
            .param("payment", paymentId)
            .param("body", mapper.writeValueAsString(body))
            .param("now", Timestamp.from(now))
            .update()
    }

    fun due(limit: Int = 100): List<String> = jdbc
        .sql("SELECT id FROM webhook_deliveries WHERE status = 'PENDING' AND next_attempt_at <= :now ORDER BY created_at, id LIMIT :limit")
        .param("now", Timestamp.from(clock.instant()))
        .param("limit", limit)
        .query(String::class.java)
        .list()

    private data class Claimed(val merchantId: String, val type: String, val paymentId: String, val body: String, val attempts: Int)

    fun deliver(id: String) {
        val c: Claimed =
            tx.execute {
                jdbc
                    .sql(
                        "SELECT merchant_id, event_type, payment_id, body, attempts FROM webhook_deliveries " +
                            "WHERE id = :id AND status = 'PENDING' AND next_attempt_at <= :now FOR UPDATE SKIP LOCKED",
                    ).param("id", id)
                    .param("now", Timestamp.from(clock.instant()))
                    .query { rs, _ -> Claimed(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getInt(5)) }
                    .optional()
                    .orElse(null)
                    ?.also { lease(id) }
            } ?: return
        val merchant = registry.merchant(c.merchantId) ?: return
        val status = notifications.webhook(id, merchant, c.type, c.paymentId, c.body)
        val attempt = c.attempts + 1
        // 2xx: handed over. 400, 404, 409: the notification service will never take it (a bug or an
        // endpoint registered before stage N), so retrying cannot help. Anything else: try again.
        val outcome =
            when (status) {
                in 200..299 -> "HANDED_OFF"
                400, 404, 409 -> "REFUSED"
                else -> "PENDING"
            }
        val next = if (outcome == "PENDING") clock.instant() + backoff(attempt) else null
        jdbc
            .sql(
                """
                UPDATE webhook_deliveries SET attempts = :a, last_status_code = :code, next_attempt_at = :next, status = :status,
                       delivered_at = :at
                WHERE id = :id AND status = 'PENDING'
                """.trimIndent(),
            ).param("a", attempt)
            .param("code", status.takeIf { it > 0 }, java.sql.Types.INTEGER)
            .param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
            .param("status", outcome)
            .param("at", if (outcome == "HANDED_OFF") Timestamp.from(clock.instant()) else null, java.sql.Types.TIMESTAMP)
            .param("id", id)
            .update()
        if (outcome == "REFUSED") {
            log.error("webhook refused by the notification service delivery_id={} type={} status={}", id, c.type, status)
        } else if (outcome == "PENDING") {
            log.warn("notification service unavailable delivery_id={} attempt={} status={}", id, attempt, status)
        }
    }

    private fun lease(id: String) {
        jdbc
            .sql("UPDATE webhook_deliveries SET next_attempt_at = :at WHERE id = :id")
            .param("at", Timestamp.from(clock.instant() + LEASE))
            .param("id", id)
            .update()
    }

    companion object {
        val LEASE: Duration = Duration.ofSeconds(30)

        /** 1 s, 2 s, 4 s ... capped at 5 minutes; a hand-off is never given up. */
        fun backoff(attempt: Int): Duration = Duration.ofSeconds(1L shl (attempt - 1).coerceIn(0, 8)).coerceAtMost(Duration.ofMinutes(5))
    }
}
