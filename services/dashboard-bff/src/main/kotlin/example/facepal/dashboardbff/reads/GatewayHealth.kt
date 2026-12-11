package example.facepal.dashboardbff.reads

import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.math.ceil

/**
 * The gateway's health as this BFF sees it (BRD IN-01, ADR-0029 1b): every call to gateway-v1
 * from the last 5 minutes, kept in memory. A call counts as answered unless it got no answer
 * or a 502, 503 or 504; a refusal is still an answer.
 */
@Component
class GatewayHealth(private val clock: Clock) {
    private data class Call(val at: Instant, val ok: Boolean, val ms: Long)

    private val calls = ArrayDeque<Call>()
    private var state: Pair<String, Instant>? = null

    @Synchronized
    fun record(status: Int?, ms: Long) {
        val now = clock.instant()
        calls.addLast(Call(now, status != null && status !in UNANSWERED, ms.coerceAtLeast(0)))
        while (calls.isNotEmpty() && calls.first().at.isBefore(now.minus(WINDOW))) calls.removeFirst()
    }

    /** The `gateway` entry of the status page, in gateway-v1 IntegrationStatus form. */
    @Synchronized
    fun status(): Map<String, Any?> {
        val now = clock.instant()
        val recent = calls.filter { !it.at.isBefore(now.minus(WINDOW)) }
        val lastMinute = recent.filter { !it.at.isBefore(now.minus(DOWN_AFTER)) }
        val failed = recent.count { !it.ok }
        val rate = if (recent.isEmpty()) BigDecimal.ZERO else BigDecimal(failed).divide(BigDecimal(recent.size), 4, RoundingMode.HALF_UP)
        val p95 =
            recent.filter { it.ok }.map { it.ms }.sorted().takeIf { it.isNotEmpty() }?.let {
                it[(ceil(0.95 * it.size).toInt() - 1).coerceIn(0, it.size - 1)]
            }
        val (current, reason) =
            when {
                lastMinute.isNotEmpty() && lastMinute.none { it.ok } -> "DOWN" to "NO_ANSWER"
                rate > LIMIT -> "DEGRADED" to "ERRORS"
                (p95 ?: 0) > SLOW_MS -> "DEGRADED" to "SLOW"
                else -> "OPERATIONAL" to null
            }
        val since = state?.takeIf { it.first == current }?.second ?: now
        state = current to since
        return linkedMapOf<String, Any?>(
            "service" to "gateway",
            "state" to current,
            "state_reason" to reason,
            "since" to since.toString(),
            "checked_at" to now.toString(),
            "last_success_at" to recent.lastOrNull { it.ok }?.at?.toString(),
            "latency_ms_p95" to p95,
            "error_rate" to rate.setScale(4).toPlainString(),
            "answers" to recent.size,
        ).filterValues { it != null }
    }

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(5)
        val DOWN_AFTER: Duration = Duration.ofSeconds(60)
        val LIMIT = BigDecimal("0.05")
        const val SLOW_MS = 1_000L
        private val UNANSWERED = setOf(502, 503, 504)
    }
}
