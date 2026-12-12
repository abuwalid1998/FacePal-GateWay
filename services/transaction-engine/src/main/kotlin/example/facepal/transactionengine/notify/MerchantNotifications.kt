package example.facepal.transactionengine.notify

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/**
 * A fact the merchant API needs (ADR-0017): a payment changed status, or a refund was created.
 * Field names are the wire names of `POST /internal/v1/payment-events` on the merchant API.
 * IDs, status and amounts only; never an account, a reference or a customer detail.
 */
data class PaymentFact(
    val id: String,
    val kind: String, // PAYMENT_STATUS or REFUND_CREATED
    val paymentId: String,
    val requestId: String,
    val merchantId: String,
    val merchantTenantId: String,
    val seq: Int, // the payment's transition number: the merchant API ignores older facts
    val status: String,
    val posResult: String,
    val reasonCode: String?,
    val endToEndId: String,
    val amount: String,
    val currency: String,
    val orderReference: String?,
    val occurredAt: String,
    val refundId: String? = null,
    val refundAmount: String? = null,
    val refundStatus: String? = null,
    /** FacePal's fee, on FINAL only (ADR-0036). */
    val fee: String? = null,
)

/** Delivers one fact; throws if the merchant API did not take it. */
fun interface MerchantEvents {
    fun deliver(fact: PaymentFact, payloadJson: String)
}

class HttpMerchantEvents(private val client: RestClient) : MerchantEvents {
    override fun deliver(fact: PaymentFact, payloadJson: String) {
        client
            .post()
            .uri("/internal/v1/payment-events")
            .header("Idempotency-Key", fact.id)
            .header("Content-Type", "application/json")
            .body(payloadJson)
            .exchange { _, response ->
                if (!response.statusCode.is2xxSuccessful) error("merchant API answered ${response.statusCode.value()}")
            }
    }
}

/**
 * The queue of facts for the merchant API. [enqueue] runs in the transaction of the change, so
 * a fact exists exactly when its change committed; [deliver] posts it outside any transaction
 * and deletes it once accepted. Delivery is at least once; the merchant API ignores repeats.
 */
class MerchantNotifications(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val sink: MerchantEvents,
) {
    private val log = LoggerFactory.getLogger(MerchantNotifications::class.java)

    fun newId(): String = Ids.new("ntf", clock.instant())

    fun enqueue(fact: PaymentFact) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) { "facts are written with the change" }
        val now = Timestamp.from(clock.instant())
        jdbc
            .sql(
                "INSERT INTO merchant_notifications (id, payment_id, seq, payload, next_attempt_at, created_at) " +
                    "VALUES (:id, :payment, :seq, :payload, :now, :now)",
            ).param("id", fact.id)
            .param("payment", fact.paymentId)
            .param("seq", fact.seq)
            .param("payload", mapper.writeValueAsString(fact))
            .param("now", now)
            .update()
    }

    fun due(limit: Int = 100): List<String> = jdbc
        .sql("SELECT id FROM merchant_notifications WHERE next_attempt_at <= :now ORDER BY created_at, payment_id, seq, id LIMIT :limit")
        .param("now", Timestamp.from(clock.instant()))
        .param("limit", limit)
        .query(String::class.java)
        .list()

    /** Claims the fact for [LEASE] (other replicas skip it), posts it, then deletes or backs off. */
    fun deliver(id: String) {
        val claimed: Pair<String, Int>? =
            tx.execute {
                jdbc
                    .sql(
                        "SELECT payload, attempts FROM merchant_notifications WHERE id = :id AND next_attempt_at <= :now " +
                            "FOR UPDATE SKIP LOCKED",
                    ).param("id", id)
                    .param("now", Timestamp.from(clock.instant()))
                    .query { rs, _ -> rs.getString(1) to rs.getInt(2) }
                    .optional()
                    .orElse(null)
                    ?.also { setNext(id, it.second + 1, clock.instant() + LEASE) }
            }
        val (payload, attempts) = claimed ?: return
        val ok =
            try {
                sink.deliver(mapper.readValue(payload, PaymentFact::class.java), payload)
                true
            } catch (e: Exception) {
                log.warn(
                    "merchant API did not take a fact notification_id={} attempt={} error={}",
                    id,
                    attempts + 1,
                    e.javaClass.simpleName,
                )
                false
            }
        if (ok) {
            jdbc.sql("DELETE FROM merchant_notifications WHERE id = :id").param("id", id).update()
        } else {
            setNext(id, attempts + 1, clock.instant() + backoff(attempts + 1))
        }
    }

    private fun setNext(id: String, attempts: Int, at: java.time.Instant) {
        jdbc
            .sql("UPDATE merchant_notifications SET attempts = :a, next_attempt_at = :at WHERE id = :id")
            .param("a", attempts)
            .param("at", Timestamp.from(at))
            .param("id", id)
            .update()
    }

    companion object {
        val LEASE: Duration = Duration.ofSeconds(30)

        /** 1 s, 2 s, 4 s ... capped at 5 minutes. The merchant API is ours: never give up. */
        fun backoff(attempt: Int): Duration = Duration.ofSeconds(1L shl (attempt - 1).coerceIn(0, 8)).coerceAtMost(Duration.ofMinutes(5))
    }
}
