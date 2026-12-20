package example.facepal.transactionengine.reports

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import example.facepal.kit.ApiProblem
import example.facepal.kit.ReportPeriod
import example.facepal.kit.ReportPeriod.Companion.rate
import example.facepal.transactionengine.EngineProperties
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * gateway-v1 `getReportData` (RP-F1, ADR-0030): the figures of the payment reports the engine
 * holds the data for. Aggregates only, worked out in SQL so a period of a million payments stays
 * a handful of rows; never a customer field. Every cell is a string or null, as it goes in the
 * file. The dashboard adds the watermark, the hash and the history.
 */
@Component
class Reports(private val jdbc: JdbcClient, private val clock: Clock, props: EngineProperties) {
    /** Each bank's `rate_limits.per_second` from its tenant file (RP-02's capacity). */
    private val perSecond: Map<String, Long> = ratesPerSecond(props.tenantsDir)

    fun run(tenant: String, reportId: String, from: String?, to: String?, timeZone: String, merchantId: String?): Map<String, Any?> {
        val period = ReportPeriod.parse(from, to, timeZone)
        ReportPeriod.merchant(merchantId)
        val now = clock.instant()
        val (columns, rows) =
            when (reportId) {
                "RP-01" -> dailySummary(tenant, period, merchantId)
                "RP-02" -> hourlyLoad(tenant, period, merchantId)
                "RP-03" -> failures(tenant, period, merchantId)
                "RP-04" -> timeToCredit(tenant, period, merchantId)
                "RP-05" -> exceptionsAgeing(tenant, now)
                "RP-06" -> resolutions(tenant, period)
                "RP-07" -> channelMix(tenant, period, merchantId)
                "RP-25" -> recallsAndRefunds(tenant, period, merchantId)
                "RP-29" -> disputes(tenant, period)
                "RP-30" -> integrationHealth(tenant, period, now)
                else -> throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such report")
            }
        return mapOf(
            "report_id" to reportId,
            "from" to period.from.toString(),
            "to" to period.to.toString(),
            "time_zone" to period.zone.id,
            "generated_at" to now.toString(),
            "columns" to columns,
            "rows" to rows,
        )
    }

    /** RP-01: payments per day, funding source and currency; credited value as a decimal string. */
    private fun dailySummary(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        data class Cell(val status: String, val n: Long, val value: BigDecimal)
        val groups =
            jdbc
                .sql(
                    """
                    SELECT CAST(created_at AT TIME ZONE :zone AS DATE) AS day, rail, currency, status,
                           count(*) AS n, sum(CAST(amount AS NUMERIC)) AS value
                    FROM payments
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end ${merchantClause(merchant, "")}
                    GROUP BY 1, 2, 3, 4
                    """.trimIndent(),
                ).params(params(tenant, p, merchant))
                .query { rs, _ ->
                    listOf(rs.getString("day"), rs.getString("rail"), rs.getString("currency")) to
                        Cell(rs.getString("status"), rs.getLong("n"), rs.getBigDecimal("value"))
                }.list()
                .groupBy({ it.first }, { it.second })
        val rows =
            groups.entries.sortedWith(compareBy({ it.key[0] }, { it.key[1] }, { it.key[2] })).map { (key, cells) ->
                val total = cells.sumOf { it.n }
                val credited = cells.filter { it.status in CREDITED }
                val failed = cells.filter { it.status in FAILED }.sumOf { it.n }
                val creditedCount = credited.sumOf { it.n }
                listOf(
                    key[0],
                    if (key[1] == "card") "card" else "account",
                    key[2],
                    total.toString(),
                    creditedCount.toString(),
                    failed.toString(),
                    (total - creditedCount - failed).toString(),
                    rate(creditedCount, total),
                    credited.fold(BigDecimal.ZERO) { a, c -> a + c.value }.setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                )
            }
        return listOf(
            "date",
            "funding_source",
            "currency",
            "payments",
            "credited",
            "failed",
            "in_progress",
            "success_rate",
            "credited_value",
        ) to rows
    }

    /** RP-03: failed payments by end state, reason code and the station that stopped them. */
    private fun failures(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        val params = params(tenant, p, merchant)
        val total =
            jdbc
                .sql(
                    """
                    SELECT count(*) FROM payments
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end ${merchantClause(merchant, "")}
                    """.trimIndent(),
                ).params(params)
                .query(Long::class.java)
                .single()
        data class Failure(val status: String, val reason: String?, val station: String, val n: Long)
        val rows =
            jdbc
                .sql(
                    """
                    SELECT p.status, p.reason_code, t.from_status, count(*) AS n
                    FROM payments p
                    LEFT JOIN payment_transitions t ON t.payment_id = p.id AND t.to_status = p.status
                    WHERE p.tenant_id = :tenant AND p.created_at >= :start AND p.created_at < :end
                      AND p.status IN (:failed) ${merchantClause(merchant, "p.")}
                    GROUP BY 1, 2, 3
                    """.trimIndent(),
                ).params(params + ("failed" to FAILED.toList()))
                .query { rs, _ ->
                    Failure(rs.getString(1), rs.getString(2), station(rs.getString(1), rs.getString(3)), rs.getLong(4))
                }.list()
                // Two routes into the same state from one station are one row.
                .groupBy { Triple(it.status, it.reason, it.station) }
                .map { (k, v) -> Failure(k.first, k.second, k.third, v.sumOf { it.n }) }
                .sortedWith(compareByDescending<Failure> { it.n }.thenBy { it.status }.thenBy { it.reason ?: "" }.thenBy { it.station })
                .map { listOf(it.status, it.reason, it.station, it.n.toString(), rate(it.n, total)) }
        return listOf("status", "reason_code", "station", "payments", "share_of_all") to rows
    }

    /**
     * RP-04: how long each station took, per day, against the 10-second iBURAQ rule. Account
     * payments only (card payments answer through the acquirer, ADR-0025). Nearest-rank
     * percentiles (`percentile_disc`), like the integration monitor's.
     */
    private fun timeToCredit(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        val rows =
            jdbc
                .sql(
                    """
                    WITH s AS (
                        SELECT CAST(p.created_at AT TIME ZONE :zone AS DATE) AS day,
                               min(t.at) FILTER (WHERE t.to_status = 'CREATED') AS created,
                               max(t.at) FILTER (WHERE t.to_status = 'SUBMITTED') AS submitted,
                               min(t.at) FILTER (WHERE t.to_status = 'SENT') AS sent,
                               min(t.at) FILTER (WHERE t.to_status = 'CREDITED') AS credited
                        FROM payments p JOIN payment_transitions t ON t.payment_id = p.id
                        WHERE p.tenant_id = :tenant AND p.rail = 'bank'
                          AND p.created_at >= :start AND p.created_at < :end ${merchantClause(merchant, "p.")}
                        GROUP BY p.id, 1
                    ), legs AS (
                        SELECT day, 1 AS o, 'gateway' AS station, submitted - created AS took FROM s
                        UNION ALL SELECT day, 2, 'bank', sent - submitted FROM s
                        UNION ALL SELECT day, 3, 'iburaq', credited - sent FROM s
                        UNION ALL SELECT day, 4, 'end_to_end', credited - created FROM s
                    ), ms AS (
                        SELECT day, o, station, CAST(round(EXTRACT(EPOCH FROM took) * 1000) AS BIGINT) AS ms
                        FROM legs WHERE took IS NOT NULL
                    )
                    SELECT day, station, count(*) AS n,
                           percentile_disc(0.5) WITHIN GROUP (ORDER BY ms) AS p50,
                           percentile_disc(0.95) WITHIN GROUP (ORDER BY ms) AS p95,
                           count(*) FILTER (WHERE ms > 10000) AS slow
                    FROM ms GROUP BY day, o, station ORDER BY day, o
                    """.trimIndent(),
                ).params(params(tenant, p, merchant))
                .query { rs, _ ->
                    listOf(
                        rs.getString("day"),
                        rs.getString("station"),
                        rs.getLong("n").toString(),
                        rs.getLong("p50").toString(),
                        rs.getLong("p95").toString(),
                        rs.getLong("slow").toString(),
                    )
                }.list()
        return listOf("date", "station", "payments", "p50_ms", "p95_ms", "over_10s") to rows
    }

    /**
     * RP-02 (ADR-0050): payments per day and hour in the bank's time zone, the busiest minute of
     * the hour and its count, and that count as a share of what the bank may send in a minute
     * (`rate_limits.per_second` × 60). Null when the tenant file names no limit.
     */
    private fun hourlyLoad(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        val perMinute = perSecond[tenant]?.let { it * 60 }
        val rows =
            jdbc
                .sql(
                    """
                    WITH m AS (
                        SELECT date_trunc('minute', created_at AT TIME ZONE :zone) AS minute, count(*) AS n
                        FROM payments
                        WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end ${merchantClause(merchant, "")}
                        GROUP BY 1
                    ), h AS (
                        SELECT date_trunc('hour', minute) AS hour, minute, n,
                               row_number() OVER (PARTITION BY date_trunc('hour', minute) ORDER BY n DESC, minute) AS r,
                               sum(n) OVER (PARTITION BY date_trunc('hour', minute)) AS total
                        FROM m
                    )
                    SELECT to_char(hour, 'YYYY-MM-DD') AS day, to_char(hour, 'HH24') AS hh, total, to_char(minute, 'HH24:MI') AS peak, n
                    FROM h WHERE r = 1 ORDER BY hour
                    """.trimIndent(),
                ).params(params(tenant, p, merchant))
                .query { rs, _ ->
                    val peak = rs.getLong("n")
                    listOf(
                        rs.getString("day"),
                        rs.getString("hh"),
                        rs.getLong("total").toString(),
                        rs.getString("peak"),
                        peak.toString(),
                        perMinute?.let { rate(peak, it) },
                    )
                }.list()
        return listOf("date", "hour", "payments", "peak_minute", "peak_minute_payments", "capacity_used") to rows
    }

    /**
     * RP-06 (ADR-0050): exceptions closed in the period, per resolver (the bank user ID, or
     * `facepal` when the engine closed it, as a retry that went through) and type: resolved or
     * written off, and whether that was by the service level the exception carried.
     */
    private fun resolutions(tenant: String, p: ReportPeriod): Pair<List<String>, List<List<String?>>> {
        val rows =
            jdbc
                .sql(
                    """
                    SELECT COALESCE(c.actor_sub, 'facepal') AS resolver, e.type, count(*) AS n,
                           count(*) FILTER (WHERE c.after_status = 'RESOLVED') AS resolved,
                           count(*) FILTER (WHERE c.after_status = 'WRITTEN_OFF') AS written_off,
                           count(*) FILTER (WHERE c.at <= e.due_at) AS within
                    FROM exception_changes c JOIN exceptions e ON e.id = c.exception_id
                    WHERE e.tenant_id = :tenant AND c.at >= :start AND c.at < :end
                      AND c.after_status IN ('RESOLVED', 'WRITTEN_OFF')
                    GROUP BY 1, 2 ORDER BY 1, 2
                    """.trimIndent(),
                ).params(params(tenant, p, null))
                .query { rs, _ ->
                    val n = rs.getLong("n")
                    val within = rs.getLong("within")
                    listOf(
                        rs.getString("resolver"),
                        rs.getString("type"),
                        n.toString(),
                        rs.getLong("resolved").toString(),
                        rs.getLong("written_off").toString(),
                        within.toString(),
                        (n - within).toString(),
                    )
                }.list()
        return listOf("resolver", "type", "closed", "resolved", "written_off", "within_service_level", "outside_service_level") to rows
    }

    /**
     * RP-07 (ADR-0050): payments per month (in the bank's time zone), channel and funding source,
     * with their share of the month and the credited value. The channel arrives at hand-over;
     * payments without one are `unknown`. There is no wallet funding yet.
     */
    private fun channelMix(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        data class Line(
            val month: String,
            val channel: String,
            val funding: String,
            val currency: String,
            val n: Long,
            val credited: BigDecimal,
        )
        val lines =
            jdbc
                .sql(
                    """
                    SELECT to_char(created_at AT TIME ZONE :zone, 'YYYY-MM') AS month, COALESCE(channel, 'unknown') AS channel,
                           CASE WHEN rail = 'card' THEN 'card' ELSE 'account' END AS funding, currency, count(*) AS n,
                           COALESCE(sum(CAST(amount AS NUMERIC)) FILTER (WHERE status IN (:credited)), 0) AS credited
                    FROM payments
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end ${merchantClause(merchant, "")}
                    GROUP BY 1, 2, 3, 4 ORDER BY 1, 2, 3, 4
                    """.trimIndent(),
                ).params(params(tenant, p, merchant) + ("credited" to CREDITED.toList()))
                .query { rs, _ ->
                    Line(
                        rs.getString("month"),
                        rs.getString("channel"),
                        rs.getString("funding"),
                        rs.getString("currency"),
                        rs.getLong("n"),
                        rs.getBigDecimal("credited"),
                    )
                }.list()
        val perMonth = lines.groupBy { it.month }.mapValues { (_, v) -> v.sumOf { it.n } }
        val rows =
            lines.map {
                listOf(
                    it.month,
                    it.channel,
                    it.funding,
                    it.currency,
                    it.n.toString(),
                    rate(it.n, perMonth.getValue(it.month)),
                    it.credited.setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                )
            }
        return listOf("month", "channel", "funding_source", "currency", "payments", "share_of_month", "credited_value") to rows
    }

    /**
     * RP-25 (ADR-0050): recalls and refunds of the bank's payments asked for in the period, per
     * kind, status and currency: how many, how many a second person approved, the amount asked
     * for (a recall asks for the whole payment) and the amount that came back (an accepted
     * recall, a completed refund).
     */
    private fun recallsAndRefunds(tenant: String, p: ReportPeriod, merchant: String?): Pair<List<String>, List<List<String?>>> {
        val rows =
            jdbc
                .sql(
                    """
                    WITH k AS (
                        SELECT 'recall' AS kind, r.status, p.currency, r.checker_sub, CAST(p.amount AS NUMERIC) AS asked,
                               CASE WHEN r.status = 'ACCEPTED' THEN CAST(p.amount AS NUMERIC) ELSE 0 END AS returned
                        FROM recalls r JOIN payments p ON p.id = r.payment_id
                        WHERE r.tenant_id = :tenant AND r.requested_at >= :start AND r.requested_at < :end ${merchantClause(merchant, "p.")}
                        UNION ALL
                        SELECT 'refund', f.status, f.currency, f.checker_sub, CAST(f.amount AS NUMERIC),
                               CASE WHEN f.status = 'COMPLETED' THEN CAST(f.amount AS NUMERIC) ELSE 0 END
                        FROM refunds f JOIN payments p ON p.id = f.payment_id
                        WHERE f.tenant_id = :tenant AND f.created_at >= :start AND f.created_at < :end ${merchantClause(merchant, "p.")}
                    )
                    SELECT kind, status, currency, count(*) AS n, count(checker_sub) AS checked, sum(asked) AS asked, sum(returned) AS returned
                    FROM k GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
                    """.trimIndent(),
                ).params(params(tenant, p, merchant))
                .query { rs, _ ->
                    listOf(
                        rs.getString("kind"),
                        rs.getString("status"),
                        rs.getString("currency"),
                        rs.getLong("n").toString(),
                        rs.getLong("checked").toString(),
                        rs.getBigDecimal("asked").setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                        rs.getBigDecimal("returned").setScale(2, RoundingMode.UNNECESSARY).toPlainString(),
                    )
                }.list()
        return listOf(
            "request_type",
            "request_status",
            "currency",
            "requests",
            "approved_by_checker",
            "amount_requested",
            "amount_returned",
        ) to
            rows
    }

    /** RP-05: open exceptions now, by type and how long they have been open. */
    private fun exceptionsAgeing(tenant: String, now: Instant): Pair<List<String>, List<List<String?>>> {
        val rows =
            jdbc
                .sql(
                    """
                    SELECT type,
                           CASE WHEN raised_at > :h1 THEN 1 WHEN raised_at > :h4 THEN 2 WHEN raised_at > :d1 THEN 3
                                WHEN raised_at > :d3 THEN 4 ELSE 5 END AS band,
                           count(*) AS n, count(*) FILTER (WHERE due_at < :now) AS past_due, min(raised_at) AS oldest
                    FROM exceptions
                    WHERE tenant_id = :tenant AND status IN ('OPEN', 'IN_PROGRESS', 'AWAITING_APPROVAL')
                    GROUP BY 1, 2 ORDER BY 1, 2
                    """.trimIndent(),
                ).param("tenant", tenant)
                .param("now", Timestamp.from(now))
                .param("h1", Timestamp.from(now.minus(Duration.ofHours(1))))
                .param("h4", Timestamp.from(now.minus(Duration.ofHours(4))))
                .param("d1", Timestamp.from(now.minus(Duration.ofDays(1))))
                .param("d3", Timestamp.from(now.minus(Duration.ofDays(3))))
                .query { rs, _ ->
                    listOf(
                        rs.getString("type"),
                        BANDS[rs.getInt("band") - 1],
                        rs.getLong("n").toString(),
                        rs.getLong("past_due").toString(),
                        rs.getTimestamp("oldest").toInstant().truncatedTo(ChronoUnit.SECONDS).toString(),
                    )
                }.list()
        return listOf("type", "age_band", "open", "past_due", "oldest_raised_at") to rows
    }

    /**
     * RP-30 (ADR-0029): per service, the incidents that overlap the period, the minutes not
     * Operational within it, and the share of the period (up to now) that was Operational.
     */
    private fun integrationHealth(tenant: String, p: ReportPeriod, now: Instant): Pair<List<String>, List<List<String?>>> {
        val end = if (p.end.isAfter(now)) now else p.end
        val span = Duration.between(p.start, end).seconds.coerceAtLeast(0)
        val rows =
            jdbc
                .sql(
                    """
                    WITH services AS (
                        SELECT service FROM integration_status WHERE tenant_id = :tenant
                        UNION SELECT service FROM integration_incidents WHERE tenant_id = :tenant
                    ), hit AS (
                        SELECT service, ended_at,
                               EXTRACT(EPOCH FROM (LEAST(COALESCE(ended_at, :now), :end) - GREATEST(started_at, :start))) AS secs
                        FROM integration_incidents
                        WHERE tenant_id = :tenant AND started_at < :end AND COALESCE(ended_at, :now) > :start
                    )
                    SELECT s.service, count(h.service) AS n, count(h.service) FILTER (WHERE h.ended_at IS NULL) AS open_now,
                           CAST(COALESCE(sum(h.secs), 0) AS BIGINT) AS secs
                    FROM services s LEFT JOIN hit h ON h.service = s.service
                    GROUP BY s.service ORDER BY s.service
                    """.trimIndent(),
                ).param("tenant", tenant)
                .param("start", Timestamp.from(p.start))
                .param("end", Timestamp.from(end))
                .param("now", Timestamp.from(now))
                .query { rs, _ ->
                    val secs = rs.getLong("secs")
                    listOf(
                        rs.getString("service"),
                        rs.getLong("n").toString(),
                        rs.getLong("open_now").toString(),
                        ((secs + 59) / 60).toString(),
                        rate((span - secs).coerceAtLeast(0), span),
                    )
                }.list()
        return listOf("service", "incidents", "open_now", "minutes_affected", "availability") to rows
    }

    /**
     * RP-29 (ADR-0063): customer disputes opened in the period, per kind, channel and outcome
     * (`open` until closed, `written_off` when two supervisors wrote it off): how many, how many
     * are closed, how many closed by the due time EX-08 carries (3 days), and the median whole
     * hours to close. Counts only, for compliance and executives.
     */
    private fun disputes(tenant: String, p: ReportPeriod): Pair<List<String>, List<List<String?>>> {
        val rows =
            jdbc
                .sql(
                    """
                    SELECT d.kind, d.channel,
                           COALESCE(d.outcome, CASE WHEN e.status = 'WRITTEN_OFF' THEN 'written_off' ELSE 'open' END) AS outcome,
                           count(*) AS n, count(d.closed_at) AS closed,
                           count(*) FILTER (WHERE d.closed_at <= e.due_at) AS in_time,
                           percentile_cont(0.5) WITHIN GROUP (ORDER BY EXTRACT(EPOCH FROM d.closed_at - d.opened_at)) AS median_s
                    FROM disputes d JOIN exceptions e ON e.id = d.exception_id
                    WHERE d.tenant_id = :tenant AND d.opened_at >= :start AND d.opened_at < :end
                    GROUP BY 1, 2, 3 ORDER BY 1, 2, 3
                    """.trimIndent(),
                ).params(params(tenant, p, null))
                .query { rs, _ ->
                    val median = rs.getDouble("median_s").takeUnless { rs.wasNull() }
                    listOf(
                        rs.getString("kind"),
                        rs.getString("channel"),
                        rs.getString("outcome"),
                        rs.getLong("n").toString(),
                        rs.getLong("closed").toString(),
                        rs.getLong("in_time").toString(),
                        median?.let { (it / 3600).toLong().toString() },
                    )
                }.list()
        return listOf("kind", "channel", "outcome", "disputes", "closed", "closed_in_time", "median_hours_to_close") to rows
    }

    private fun params(tenant: String, p: ReportPeriod, merchant: String?): Map<String, Any?> = mapOf(
        "tenant" to tenant,
        "zone" to p.zone.id,
        "start" to Timestamp.from(p.start),
        "end" to Timestamp.from(p.end),
    ) + (if (merchant != null) mapOf("merchant" to merchant) else emptyMap())

    private fun merchantClause(merchant: String?, alias: String) = if (merchant != null) "AND ${alias}merchant_id = :merchant" else ""

    companion object {
        private val CREDITED = setOf("CREDITED", "FINAL", "REFUNDED")
        private val FAILED = setOf("DECLINED", "REJECTED", "EXPIRED", "CANCELLED")
        private val BANDS = listOf("under_1h", "1h_to_4h", "4h_to_24h", "1d_to_3d", "over_3d")

        /** `rate_limits.per_second` per bank ID from the tenant files; banks without one are left out. */
        fun ratesPerSecond(tenantsDir: String): Map<String, Long> {
            val yaml = YAMLMapper()
            return (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                .mapNotNull { f ->
                    val t = yaml.readTree(f)
                    val n = t.path("rate_limits").path("per_second")
                    if (t.path("id").isTextual && n.canConvertToLong() && n.asLong() > 0) t.path("id").asText() to n.asLong() else null
                }.toMap()
        }

        /** Where a failed payment stopped: the station it was waiting at when it ended. */
        fun station(status: String, from: String?): String = when {
            status == "REJECTED" -> "iburaq"
            from == "SUBMITTED" -> "bank"
            from == "SENT" || from == "UNKNOWN" -> "iburaq"
            else -> "gateway"
        }
    }
}
