package example.facepal.transactionengine.reports

import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/**
 * gateway-v1 `getReportData` (RP-F1, ADR-0030): the figures of the payment reports the engine
 * holds the data for. Aggregates only, worked out in SQL so a period of a million payments stays
 * a handful of rows; never a customer field. Every cell is a string or null, as it goes in the
 * file. The dashboard adds the watermark, the hash and the history.
 */
@Component
class Reports(private val jdbc: JdbcClient, private val clock: Clock) {
    data class Period(val from: LocalDate, val to: LocalDate, val zone: ZoneId) {
        val start: Instant get() = from.atStartOfDay(zone).toInstant()
        val end: Instant get() = to.plusDays(1).atStartOfDay(zone).toInstant()
    }

    fun run(tenant: String, reportId: String, from: String?, to: String?, timeZone: String, merchantId: String?): Map<String, Any?> {
        val period = period(from, to, timeZone)
        if (merchantId != null && !MERCHANT.matches(merchantId)) bad("merchant_id is mer_ and letters or digits")
        val now = clock.instant()
        val (columns, rows) =
            when (reportId) {
                "RP-01" -> dailySummary(tenant, period, merchantId)
                "RP-03" -> failures(tenant, period, merchantId)
                "RP-04" -> timeToCredit(tenant, period, merchantId)
                "RP-05" -> exceptionsAgeing(tenant, now)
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
    private fun dailySummary(tenant: String, p: Period, merchant: String?): Pair<List<String>, List<List<String?>>> {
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
    private fun failures(tenant: String, p: Period, merchant: String?): Pair<List<String>, List<List<String?>>> {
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
    private fun timeToCredit(tenant: String, p: Period, merchant: String?): Pair<List<String>, List<List<String?>>> {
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
    private fun integrationHealth(tenant: String, p: Period, now: Instant): Pair<List<String>, List<List<String?>>> {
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

    private fun params(tenant: String, p: Period, merchant: String?): Map<String, Any?> = mapOf(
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
        private val MERCHANT = Regex("^mer_[0-9A-Za-z]{1,40}$")
        private const val MAX_DAYS = 400L

        /** Where a failed payment stopped: the station it was waiting at when it ended. */
        fun station(status: String, from: String?): String = when {
            status == "REJECTED" -> "iburaq"
            from == "SUBMITTED" -> "bank"
            from == "SENT" || from == "UNKNOWN" -> "iburaq"
            else -> "gateway"
        }

        /** [n] of [of] as a 4-decimal string, by integer arithmetic; null when there is nothing to divide. */
        fun rate(n: Long, of: Long): String? {
            if (of <= 0) return null
            return BigDecimal(n).divide(BigDecimal(of), 4, RoundingMode.HALF_UP).toPlainString()
        }

        fun period(from: String?, to: String?, timeZone: String): Period {
            val zone =
                try {
                    ZoneId.of(timeZone)
                } catch (e: DateTimeException) {
                    bad("unknown time zone")
                }
            if (from == null || to == null) bad("from and to are dates like 2026-12-01")
            val (f, t) =
                try {
                    LocalDate.parse(from) to LocalDate.parse(to)
                } catch (e: DateTimeParseException) {
                    bad("from and to are dates like 2026-12-01")
                }
            if (t.isBefore(f) || ChronoUnit.DAYS.between(f, t) > MAX_DAYS) bad("to is on or after from, and at most 400 days later")
            return Period(f, t, zone)
        }

        private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
    }
}
