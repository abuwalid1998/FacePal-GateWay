package example.facepal.data

import example.facepal.common.Ids
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager

/**
 * One event for Kafka, written in the same database transaction as the state change that caused
 * it. Debezium's outbox event router reads the table and publishes to [topic] keyed by
 * [aggregateId] (contracts/events/README.md). The payload must follow the Avro schema of its
 * family and must not carry face data, card numbers, account references, nonces or signatures.
 */
data class OutboxEvent(
    val topic: String,
    val tenantId: String,
    val aggregateId: String,
    val eventType: String,
    val payloadJson: String,
    val traceparent: String? = null,
)

class OutsideTransaction : IllegalStateException("Outbox writes must run inside the transaction that changes state")

class Outbox(private val jdbc: JdbcClient) {
    /** Writes the event and returns its ID. Refuses to run outside a transaction. */
    fun write(event: OutboxEvent): String {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw OutsideTransaction()
        require(TOPIC.matches(event.topic)) { "topic must look like facepal.<family>.v1" }
        val id = Ids.new("evt")
        jdbc
            .sql(
                """
                INSERT INTO outbox (id, topic, tenant_id, aggregate_id, event_type, payload, traceparent)
                VALUES (:id, :topic, :tenant, :aggregate, :type, :payload, :traceparent)
                """.trimIndent(),
            ).param("id", id)
            .param("topic", event.topic)
            .param("tenant", event.tenantId)
            .param("aggregate", event.aggregateId)
            .param("type", event.eventType)
            .param("payload", event.payloadJson)
            .param("traceparent", event.traceparent)
            .update()
        return id
    }

    private companion object {
        val TOPIC = Regex("^facepal\\.[a-z_]+\\.v[0-9]+$")
    }
}
