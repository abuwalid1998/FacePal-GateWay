package example.facepal.transactionengine.payments

import example.facepal.transactionengine.state.State
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import java.time.Clock
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong

/**
 * How many payments are in each in-flight state, and how long the oldest UNKNOWN one has been
 * unknown (design 4.12: unknown statuses resolved, 99% within 60 s). The stage W chaos
 * probes and the dashboards read them to show that every payment ends once after a failure.
 *
 * Counts come from the cell's database, so every replica publishes the same numbers: aggregate
 * them with `max`, not `sum`. Terminal states are not published; they grow without end and say
 * nothing about money in flight. Only counts and an age: no payment, tenant or account.
 */
class PaymentStates(private val jdbc: JdbcClient, meters: MeterRegistry, private val clock: Clock) {
    private val counts = IN_FLIGHT.associateWith { AtomicLong() }
    private val oldestUnknownSeconds = AtomicLong()
    private val integrations = INTEGRATIONS.flatMap { svc -> TROUBLE.map { svc to it } }.associateWith { AtomicLong() }

    init {
        for ((state, value) in counts) {
            Gauge
                .builder("facepal_payments_in_state", value) { it.get().toDouble() }
                .description("Payments in this in-flight state (the cell's database; same on every replica)")
                .tag("state", state.name)
                .register(meters)
        }
        Gauge
            .builder("facepal_payments_oldest_unknown_seconds", oldestUnknownSeconds) { it.get().toDouble() }
            .description("Seconds the oldest payment now UNKNOWN has been unknown; 0 when none is")
            .register(meters)
        // Banks whose connector or iBURAQ link is in trouble (ADR-0029's states), for the alert
        // rules in platform/observability/rules. A count per service and state: no bank is named.
        for ((key, value) in integrations) {
            Gauge
                .builder("facepal_integrations_in_state", value) { it.get().toDouble() }
                .description("Banks whose connection is in this state (integration_status; same on every replica)")
                .tag("service", key.first)
                .tag("state", key.second)
                .register(meters)
        }
    }

    @Scheduled(fixedDelayString = "\${transaction-engine.state-gauges-every:15s}")
    fun refresh() {
        val seen = mutableMapOf<String, Long>()
        jdbc
            .sql("SELECT status, count(*) AS n FROM payments WHERE status IN (:states) GROUP BY status")
            .param("states", IN_FLIGHT.map { it.name })
            .query { rs, _ -> seen[rs.getString("status")] = rs.getLong("n") }
            .list()
        for ((state, value) in counts) value.set(seen[state.name] ?: 0)
        // When each payment now UNKNOWN last went from SENT to UNKNOWN; the oldest of those.
        val since =
            jdbc
                .sql(
                    """
                    SELECT min(entered) FROM (
                        SELECT max(t.at) AS entered FROM payments p
                        JOIN payment_transitions t ON t.payment_id = p.id AND t.from_status = 'SENT' AND t.to_status = 'UNKNOWN'
                        WHERE p.status = 'UNKNOWN' GROUP BY p.id
                    ) u
                    """.trimIndent(),
                ).query { rs, _ -> rs.getTimestamp(1)?.toInstant() }
                .list()
                .firstOrNull()
        val troubled = mutableMapOf<Pair<String, String>, Long>()
        jdbc
            .sql("SELECT service, state, count(*) AS n FROM integration_status WHERE state IN (:states) GROUP BY service, state")
            .param("states", TROUBLE)
            .query { rs, _ -> troubled[rs.getString("service") to rs.getString("state")] = rs.getLong("n") }
            .list()
        for ((key, value) in integrations) value.set(troubled[key] ?: 0)
        oldestUnknownSeconds.set(since?.let { Duration.between(it, clock.instant()).seconds.coerceAtLeast(0) } ?: 0)
    }

    companion object {
        val INTEGRATIONS = listOf("connector", "iburaq")
        val TROUBLE = listOf("DEGRADED", "DOWN")
        val IN_FLIGHT = listOf(State.CREATED, State.AUTHORISED, State.HELD, State.SUBMITTED, State.SENT, State.UNKNOWN)
    }
}
