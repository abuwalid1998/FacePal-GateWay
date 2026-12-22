package example.facepal.transactionengine.integrations

import example.facepal.common.Ids
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.Timestamp
import java.sql.Types
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Optional
import kotlin.math.ceil

/**
 * The state of each connection a bank's payments depend on (BRD IN-01 to IN-03, ADR-0029): the
 * bank connector from heartbeats, iBURAQ from the pacs.002 flow the engine already records.
 * [runOnce] runs every 30 seconds; gateway-v1 `getIntegrationStatus` reads what it stored.
 */
class IntegrationMonitor(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val clock: Clock,
    private val probe: HealthProbe,
    private val banks: Set<String>,
    private val notices: StatusNotices = StatusNotices(null),
    /** What the bank set on its dashboard (ADR-0077). */
    private val limits: (String) -> MonitorLimits = { MonitorLimits() },
) {
    data class Status(
        val service: String,
        val state: String,
        val reason: String?,
        val lastSuccessAt: Instant?,
        val p95: Int?,
        val errorRate: String,
        val answers: Int,
        val unknownCount: Int? = null,
        val certificateExpiresAt: Instant? = null,
    )

    /** Heartbeats, then every bank's states, then old heartbeats go. */
    fun runOnce() {
        val monitored = probe.tenants()
        for (bank in monitored) heartbeat(bank)
        for (bank in banks + monitored) evaluate(bank)
        jdbc.sql("DELETE FROM integration_checks WHERE at < :before").param("before", ts(clock.instant().minus(KEEP_CHECKS))).update()
    }

    fun heartbeat(bank: String) {
        val p = probe.check(bank)
        jdbc
            .sql(
                """
                INSERT INTO integration_checks (tenant_id, service, at, ok, latency_ms, certificate_expires_at)
                VALUES (:t, 'connector', :at, :ok, :ms, :cert)
                """.trimIndent(),
            )
            .param("t", bank)
            .param("at", ts(clock.instant()))
            .param("ok", p.ok)
            .param("ms", p.latencyMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            .param("cert", p.certificateExpiresAt?.let(::ts), Types.TIMESTAMP)
            .update()
    }

    fun evaluate(bank: String) {
        val now = clock.instant()
        val found = listOfNotNull(if (bank in probe.tenants()) connector(bank, now) else null, iburaq(bank, now))
        tx.executeWithoutResult { found.forEach { store(bank, it, now) } }
    }

    /** The bank's rows; evaluated now if the monitor has not run for it yet. FacePal's own notices first. */
    fun list(bank: String): List<Map<String, Any?>> {
        if (rows(bank).isEmpty()) evaluate(bank)
        return notices.rows(bank, clock.instant()) + rows(bank)
    }

    /** Null until the first heartbeat: a bank is not Down before anyone has looked. */
    internal fun connector(bank: String, now: Instant): Status? {
        data class Check(val at: Instant, val ok: Boolean, val ms: Int)
        val checks =
            jdbc
                .sql("SELECT at, ok, latency_ms FROM integration_checks WHERE tenant_id = :t AND service = 'connector' AND at >= :from")
                .param("t", bank)
                .param("from", ts(now.minus(WINDOW)))
                .query { rs, _ -> Check(rs.getTimestamp(1).toInstant(), rs.getBoolean(2), rs.getInt(3)) }
                .list()
        val lastOk =
            jdbc
                .sql("SELECT max(at) FROM integration_checks WHERE tenant_id = :t AND service = 'connector' AND ok")
                .param("t", bank)
                .query { rs, _ -> Optional.ofNullable(rs.getTimestamp(1)?.toInstant()) }
                .single()
                .orElse(null)
        if (checks.isEmpty() && lastOk == null) return null
        // The last one seen: a connection that no longer opens is when the date matters most.
        val certificate =
            jdbc
                .sql(
                    """
                    SELECT certificate_expires_at FROM integration_checks
                    WHERE tenant_id = :t AND service = 'connector' AND certificate_expires_at IS NOT NULL ORDER BY at DESC LIMIT 1
                    """.trimIndent(),
                ).param("t", bank)
                .query { rs, _ -> rs.getTimestamp(1).toInstant() }
                .optional()
                .orElse(null)
        val failed = checks.count { !it.ok }
        val p95 = p95(checks.filter { it.ok }.map { it.ms.toLong() })
        val (state, reason) =
            when {
                lastOk == null || lastOk.isBefore(now.minus(HEARTBEAT_DOWN)) -> "DOWN" to "NO_HEARTBEAT"
                share(failed, checks.size) > LIMIT -> "DEGRADED" to "HEARTBEAT_ERRORS"
                (p95 ?: 0) > CONNECTOR_SLOW_MS -> "DEGRADED" to "SLOW"
                else -> "OPERATIONAL" to null
            }
        return Status("connector", state, reason, lastOk, p95, rate(failed, checks.size), checks.size, certificateExpiresAt = certificate)
    }

    internal fun iburaq(bank: String, now: Instant): Status {
        val limits = limits(bank)
        data class Answer(val credited: Boolean, val at: Instant, val sentAt: Instant?)
        val answers =
            jdbc
                .sql(
                    """
                    SELECT t.to_status, t.at, p.sent_at FROM payment_transitions t JOIN payments p ON p.id = t.payment_id
                    WHERE t.tenant_id = :t AND t.to_status IN ('CREDITED', 'REJECTED') AND t.from_status IN ('SENT', 'UNKNOWN')
                      AND t.at >= :from AND p.rail = 'bank'
                    """.trimIndent(),
                ).param("t", bank)
                .param("from", ts(now.minus(IBURAQ_WINDOW)))
                .query { rs, _ -> Answer(rs.getString(1) == "CREDITED", rs.getTimestamp(2).toInstant(), rs.getTimestamp(3)?.toInstant()) }
                .list()
        val lastAnswer =
            jdbc
                .sql(
                    """
                    SELECT max(t.at) FROM payment_transitions t JOIN payments p ON p.id = t.payment_id
                    WHERE t.tenant_id = :t AND t.to_status IN ('CREDITED', 'REJECTED') AND t.from_status IN ('SENT', 'UNKNOWN') AND p.rail = 'bank'
                    """.trimIndent(),
                ).param("t", bank)
                .query { rs, _ -> Optional.ofNullable(rs.getTimestamp(1)?.toInstant()) }
                .single()
                .orElse(null)
        val waiting =
            count(
                """
                SELECT count(*) FROM payments WHERE tenant_id = :t AND status IN ('SENT', 'UNKNOWN') AND rail = 'bank'
                  AND sent_at >= :from AND sent_at < :to
                """.trimIndent(),
                bank,
                now.minus(WINDOW),
                now.minusSeconds(limits.answerExpectedSeconds),
            )
        val unknown = count("SELECT count(*) FROM payments WHERE tenant_id = :t AND status = 'UNKNOWN' AND rail = 'bank'", bank)
        val recent = answers.count { !it.at.isBefore(now.minus(WINDOW)) }
        val rejected = answers.count { !it.credited }
        val p95 = p95(answers.filter { it.credited && it.sentAt != null }.map { Duration.between(it.sentAt, it.at).toMillis() })
        val (state, reason) =
            when {
                waiting > 0 && recent == 0 -> "DOWN" to "NO_PACS002"
                (p95 ?: 0) > limits.slowAfterSeconds * 1000 -> "DEGRADED" to "SLOW"
                answers.size >= MIN_ANSWERS && share(rejected, answers.size) > LIMIT -> "DEGRADED" to "REJECT_RATE"
                unknown >= limits.unknownLimit -> "DEGRADED" to "UNKNOWN_STATUS"
                else -> "OPERATIONAL" to null
            }
        return Status("iburaq", state, reason, lastAnswer, p95, rate(rejected, answers.size), answers.size, unknown)
    }

    /** The state keeps its `since` while it holds; incidents open, change and close with it. */
    private fun store(bank: String, s: Status, now: Instant) {
        val before =
            jdbc
                .sql("SELECT state, since FROM integration_status WHERE tenant_id = :t AND service = :s FOR UPDATE")
                .param("t", bank)
                .param("s", s.service)
                .query { rs, _ -> rs.getString(1) to rs.getTimestamp(2).toInstant() }
                .optional()
                .orElse(null)
        val since = if (before?.first == s.state) before.second else now
        jdbc
            .sql(
                """
                INSERT INTO integration_status (tenant_id, service, state, state_reason, since, last_success_at, latency_ms_p95,
                    error_rate, answers, unknown_count, checked_at, certificate_expires_at)
                VALUES (:t, :s, :state, :reason, :since, :last, :p95, :rate, :answers, :unknown, :now, :cert)
                ON CONFLICT (tenant_id, service) DO UPDATE SET state = EXCLUDED.state, state_reason = EXCLUDED.state_reason,
                    since = EXCLUDED.since, last_success_at = EXCLUDED.last_success_at, latency_ms_p95 = EXCLUDED.latency_ms_p95,
                    error_rate = EXCLUDED.error_rate, answers = EXCLUDED.answers, unknown_count = EXCLUDED.unknown_count,
                    checked_at = EXCLUDED.checked_at, certificate_expires_at = EXCLUDED.certificate_expires_at
                """.trimIndent(),
            ).param("t", bank)
            .param("s", s.service)
            .param("state", s.state)
            .param("reason", s.reason)
            .param("since", ts(since))
            .param("last", s.lastSuccessAt?.let(::ts))
            .param("p95", s.p95)
            .param("rate", s.errorRate)
            .param("answers", s.answers)
            .param("unknown", s.unknownCount)
            .param("cert", s.certificateExpiresAt?.let(::ts), Types.TIMESTAMP)
            .param("now", ts(now))
            .update()
        if (s.state == "OPERATIONAL") {
            jdbc
                .sql("UPDATE integration_incidents SET ended_at = :now WHERE tenant_id = :t AND service = :s AND ended_at IS NULL")
                .param("now", ts(now))
                .param("t", bank)
                .param("s", s.service)
                .update()
            return
        }
        val changed =
            jdbc
                .sql(
                    "UPDATE integration_incidents SET state = :state, reason = :reason WHERE tenant_id = :t AND service = :s AND ended_at IS NULL",
                )
                .param("state", s.state)
                .param("reason", s.reason)
                .param("t", bank)
                .param("s", s.service)
                .update()
        if (changed == 0) {
            jdbc
                .sql(
                    """
                    INSERT INTO integration_incidents (id, tenant_id, service, state, reason, started_at)
                    VALUES (:id, :t, :s, :state, :reason, :now) ON CONFLICT DO NOTHING
                    """.trimIndent(),
                ).param("id", Ids.new("inc", now))
                .param("t", bank)
                .param("s", s.service)
                .param("state", s.state)
                .param("reason", s.reason)
                .param("now", ts(now))
                .update()
        }
    }

    /** Incidents for the bank, newest first (IN-03; RP-30 reads them). */
    fun incidents(bank: String, limit: Int = 50): List<Map<String, Any?>> = jdbc
        .sql(
            """
            SELECT id, service, state, reason, started_at, ended_at FROM integration_incidents
            WHERE tenant_id = :t ORDER BY started_at DESC, id DESC LIMIT :limit
            """.trimIndent(),
        ).param("t", bank)
        .param("limit", limit)
        .query { rs, _ ->
            linkedMapOf<String, Any?>(
                "id" to rs.getString(1),
                "service" to rs.getString(2),
                "state" to rs.getString(3),
                "reason" to rs.getString(4),
                "started_at" to rs.getTimestamp(5).toInstant().toString(),
                "ended_at" to rs.getTimestamp(6)?.toInstant()?.toString(),
            )
        }.list()

    private fun rows(bank: String): List<Map<String, Any?>> = jdbc
        .sql(
            """
            SELECT service, state, state_reason, since, last_success_at, latency_ms_p95, error_rate, answers, unknown_count, checked_at,
              certificate_expires_at
            FROM integration_status WHERE tenant_id = :t ORDER BY service
            """.trimIndent(),
        ).param("t", bank)
        .query { rs, _ ->
            linkedMapOf<String, Any?>(
                "service" to rs.getString(1),
                "state" to rs.getString(2),
                "state_reason" to rs.getString(3),
                "since" to rs.getTimestamp(4).toInstant().toString(),
                "last_success_at" to rs.getTimestamp(5)?.toInstant()?.toString(),
                "latency_ms_p95" to rs.getObject(6) as Int?,
                "error_rate" to rs.getString(7),
                "answers" to rs.getInt(8),
                "unknown_count" to rs.getObject(9) as Int?,
                "checked_at" to rs.getTimestamp(10).toInstant().toString(),
                "certificate_expires_at" to rs.getTimestamp(11)?.toInstant()?.toString(),
            ).filterValues { it != null }
        }.list()

    private fun count(sql: String, bank: String, from: Instant? = null, to: Instant? = null): Int {
        var q = jdbc.sql(sql).param("t", bank)
        if (from != null) q = q.param("from", ts(from))
        if (to != null) q = q.param("to", ts(to))
        return q.query(Int::class.java).single()
    }

    companion object {
        val WINDOW: Duration = Duration.ofMinutes(5)
        val IBURAQ_WINDOW: Duration = Duration.ofMinutes(15)
        val HEARTBEAT_DOWN: Duration = Duration.ofSeconds(60)
        val KEEP_CHECKS: Duration = Duration.ofHours(24)
        val LIMIT = BigDecimal("0.05")
        const val CONNECTOR_SLOW_MS = 1_000L
        const val MIN_ANSWERS = 20

        private fun ts(i: Instant) = Timestamp.from(i)

        private fun share(part: Int, whole: Int): BigDecimal =
            if (whole == 0) BigDecimal.ZERO else BigDecimal(part).divide(BigDecimal(whole), 4, RoundingMode.HALF_UP)

        /** A decimal string with four places (gateway-v1 `error_rate`), never a float. */
        fun rate(part: Int, whole: Int): String = share(part, whole).setScale(4).toPlainString()

        /** Nearest-rank 95th percentile; null when there is nothing to measure. */
        fun p95(values: List<Long>): Int? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            return sorted[(ceil(0.95 * sorted.size).toInt() - 1).coerceIn(0, sorted.size - 1)].coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        }
    }
}
