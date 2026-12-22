package example.facepal.data

import org.slf4j.LoggerFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Removes what the shared tables no longer need (ADR-0084): events long since read by the outbox
 * connector, and answers kept for Idempotency-Key repeats, which the contracts promise for 24
 * hours. Both tables would otherwise grow with every payment for ever. Small batches, so no
 * payment waits for a lock; two replicas sweeping at once only find less to do.
 */
class Housekeeping(private val jdbc: JdbcClient, private val clock: Clock = Clock.systemUTC()) : AutoCloseable {
    private val log = LoggerFactory.getLogger(javaClass)
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "housekeeping").apply { isDaemon = true } }

    fun start(): Housekeeping {
        timer.scheduleWithFixedDelay({ sweep() }, 5, 60, TimeUnit.MINUTES)
        return this
    }

    fun sweep() {
        try {
            delete("DELETE FROM outbox WHERE id IN (SELECT id FROM outbox WHERE created_at < :before LIMIT $BATCH)", KEEP_EVENTS)
            delete(
                "DELETE FROM idempotency_keys WHERE (scope, idem_key) IN " +
                    "(SELECT scope, idem_key FROM idempotency_keys WHERE created_at < :before LIMIT $BATCH)",
                KEEP_ANSWERS,
            )
        } catch (e: DataAccessException) {
            // The next hour tries again; the class is enough to act on and carries no row data.
            log.warn("housekeeping failed: {}", e.javaClass.simpleName)
        }
    }

    private fun delete(sql: String, keep: Duration) {
        val before = Timestamp.from(clock.instant().minus(keep))
        do {
            val n = jdbc.sql(sql).param("before", before).update()
        } while (n == BATCH)
    }

    override fun close() {
        timer.shutdownNow()
    }

    companion object {
        /** A week: longer than any outage of Kafka or its connector we would leave unrepaired. */
        val KEEP_EVENTS: Duration = Duration.ofDays(7)

        /** Twice the 24 hours the contracts promise. */
        val KEEP_ANSWERS: Duration = Duration.ofHours(48)
        private const val BATCH = 1000
    }
}
