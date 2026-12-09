package example.facepal.merchantapi.webhooks

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.merchantapi.crypto.WebhookSignature
import example.facepal.merchantapi.registry.Merchant
import example.facepal.merchantapi.registry.Registry
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/** The merchant's server refused or could not be reached; [status] is null when nothing answered. */
class WebhookNotSent(val status: Int?, message: String) : RuntimeException(message)

/** Sends one signed webhook and returns the HTTP status. */
fun interface WebhookSender {
    fun send(url: String, body: ByteArray, signature: String): Int
}

/**
 * Plain HTTPS POST. Before each delivery the host is resolved, and loopback, private and
 * link-local addresses are refused (unless [allowPrivateAddresses], for local runs), so a
 * webhook URL cannot be used to reach FacePal's own network. Redirects are not followed.
 */
class HttpWebhookSender(private val timeout: Duration, private val allowPrivateAddresses: Boolean) : WebhookSender {
    private val client = HttpClient.newBuilder().connectTimeout(timeout).followRedirects(HttpClient.Redirect.NEVER).build()

    override fun send(url: String, body: ByteArray, signature: String): Int {
        val uri = URI(url)
        if (!allowPrivateAddresses) {
            val addresses = InetAddress.getAllByName(uri.host)
            if (addresses.any { it.isLoopbackAddress || it.isSiteLocalAddress || it.isLinkLocalAddress || it.isAnyLocalAddress }) {
                throw WebhookNotSent(null, "webhook host resolves to a private address")
            }
        }
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .header(WebhookSignature.HEADER, signature)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body))
                .build()
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()
    }
}

/**
 * Signed webhooks to merchants (M.3, design 4.11). [enqueue] runs in the transaction that
 * learned the fact; [deliver] signs with the merchant's secret at send time and posts outside
 * any transaction. Retried with back-off ([BACKOFF]); after the last attempt the delivery is
 * FAILED and `merchant.notified` says so. Stage N moves delivery to the notification service.
 */
class Webhooks(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val outbox: Outbox,
    private val registry: Registry,
    private val sender: WebhookSender,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Webhooks::class.java)

    /** Queues [type] for [merchant] if it has a webhook URL. The body is fixed now. */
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
        val attempt = c.attempts + 1
        val status: Int? =
            try {
                val url = registry.merchant(c.merchantId)?.webhookUrl ?: throw WebhookNotSent(null, "no webhook URL")
                val secret = registry.webhookSecret(c.merchantId) ?: throw WebhookNotSent(null, "no webhook secret")
                val bytes = c.body.toByteArray(Charsets.UTF_8)
                sender.send(url, bytes, WebhookSignature.sign(secret, clock.instant(), bytes))
            } catch (e: WebhookNotSent) {
                e.status
            } catch (e: Exception) {
                log.warn("webhook not sent delivery_id={} attempt={} error={}", id, attempt, e.javaClass.simpleName)
                null
            }
        tx.executeWithoutResult {
            val delivered = status != null && status in 200..299
            val last = attempt >= BACKOFF.size + 1
            val next = if (delivered || last) null else clock.instant() + BACKOFF[attempt - 1]
            jdbc
                .sql(
                    """
                    UPDATE webhook_deliveries SET attempts = :a, last_status_code = :code, next_attempt_at = :next,
                           status = :status, delivered_at = :delivered
                    WHERE id = :id
                    """.trimIndent(),
                ).param("a", attempt)
                .param("code", status, java.sql.Types.INTEGER)
                .param("next", next?.let { Timestamp.from(it) }, java.sql.Types.TIMESTAMP)
                .param(
                    "status",
                    if (delivered) {
                        "DELIVERED"
                    } else if (last) {
                        "FAILED"
                    } else {
                        "PENDING"
                    },
                )
                .param("delivered", if (delivered) Timestamp.from(clock.instant()) else null, java.sql.Types.TIMESTAMP)
                .param("id", id)
                .update()
            if (delivered || last) notified(c, attempt, delivered)
            log.info("webhook delivery_id={} type={} attempt={} status={} delivered={}", id, c.type, attempt, status, delivered)
        }
    }

    private fun lease(id: String) {
        jdbc
            .sql("UPDATE webhook_deliveries SET next_attempt_at = :at WHERE id = :id")
            .param("at", Timestamp.from(clock.instant() + LEASE))
            .param("id", id)
            .update()
    }

    /** `merchant.notified` (contracts/events/merchant.avsc) once a delivery has an end. */
    private fun notified(c: Claimed, attempts: Int, delivered: Boolean) {
        val m = registry.merchant(c.merchantId)!!
        val payload =
            mapOf(
                "id" to Ids.new("evt", clock.instant()),
                "occurred_at" to clock.millis(),
                "tenant_id" to m.tenantId,
                "traceparent" to null,
                "type" to "MERCHANT_NOTIFIED",
                "payment_id" to c.paymentId,
                "end_to_end_id" to null,
                "station" to if (delivered) "merchant" else null,
                "duration_ms" to null,
                "amount" to null,
                "currency" to null,
                "merchant_id" to m.id,
                "webhook_attempts" to attempts,
            )
        outbox.write(OutboxEvent("facepal.merchant.v1", m.tenantId, c.paymentId, "MERCHANT_NOTIFIED", mapper.writeValueAsString(payload)))
    }

    companion object {
        val LEASE: Duration = Duration.ofSeconds(30)

        /** Waits after attempts 1 to 8; the ninth attempt is the last (about 4 hours in all). */
        val BACKOFF: List<Duration> =
            listOf(10, 30, 60, 300, 900, 1800, 3600, 7200).map { Duration.ofSeconds(it.toLong()) }
    }
}
