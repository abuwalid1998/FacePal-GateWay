package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.ServiceCalendars
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** What raised an alert; payment fields are absent for a device's repeated failed checks. */
data class AlertFacts(
    val tenantId: String,
    val type: String,
    val priority: String,
    val paymentId: String? = null,
    val deviceId: String? = null,
    val fpid: String? = null,
    val merchantId: String? = null,
    val score: Int? = null,
    val band: String? = null,
    val action: String? = null,
    val fraudType: String? = null,
    val watchlistKind: String? = null,
    /** The watched account of an account hit (ADR-0079); no read answers it. */
    val accountFingerprint: String? = null,
    val amount: String? = null,
    val currency: String? = null,
)

data class AlertFilter(
    val statuses: List<String> = OPEN,
    val priority: String? = null,
    val type: String? = null,
    /** A user subject, or "none" for unassigned alerts. */
    val assignee: String? = null,
    val from: Instant? = null,
    val to: Instant? = null,
    /** ME-02 (ADR-0044): only alerts on this merchant's payments. */
    val merchantId: String? = null,
) {
    companion object {
        val OPEN = listOf("NEW", "IN_REVIEW", "ESCALATED")
    }
}

data class AlertUpdate(val status: String? = null, val assignee: String? = null, val note: String? = null, val caseId: String? = null)

/**
 * The Fraud centre's alert queue (ADR-0041, FD-01, FD-09). Raised in the same transaction as
 * the assessment or the failed check that caused it; worked by the bank's fraud team through
 * gateway-v1. Service levels from the BRD: a P1 is acknowledged within 5 minutes and resolved
 * within an hour around the clock, a P2 within 15 minutes and 4 hours of the bank's working time
 * once it has a calendar (BR-13, ADR-0070); [escalate] moves late ones up.
 */
class Alerts(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val tx: TransactionTemplate,
    private val calendars: ServiceCalendars,
) {
    fun raise(f: AlertFacts, now: Instant): String {
        val id = Ids.new("fa", now)
        val (ack, resolve) = SERVICE_LEVELS.getValue(f.priority)
        val calendar = if (f.priority in WORKING_TIME) calendars.of(f.tenantId) else null
        fun due(within: Duration): Timestamp = Timestamp.from(calendar?.plusWorking(now, within) ?: (now + within))
        jdbc.sql(
            """
            INSERT INTO fraud_alerts (id, tenant_id, type, priority, status, payment_id, device_id, fpid, merchant_id, score, band,
              action, fraud_type, watchlist_kind, account_fingerprint, amount, currency, created_at, ack_due_at, resolve_due_at, updated_at)
            VALUES (:id, :t, :type, :priority, 'NEW', :p, :d, :fpid, :m, :score, :band, :action, :ff, :wl, :af, :amount, :currency,
              :at, :ack, :resolve, :at)
            """.trimIndent(),
        ).param("id", id).param("t", f.tenantId).param("type", f.type).param("priority", f.priority).param("p", f.paymentId)
            .param("d", f.deviceId).param("fpid", f.fpid).param("m", f.merchantId).param("score", f.score).param("band", f.band)
            .param("action", f.action).param("ff", f.fraudType).param("wl", f.watchlistKind).param("af", f.accountFingerprint)
            .param("amount", f.amount?.let(::BigDecimal)).param("currency", f.currency).param("at", Timestamp.from(now))
            .param("ack", due(ack)).param("resolve", due(resolve))
            .update()
        event(f.tenantId, f.paymentId ?: f.deviceId ?: id, "FRAUD_ALERT_RAISED", now, id, f.paymentId, f.priority, "NEW", f.type)
        return id
    }

    fun list(tenant: String, f: AlertFilter, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..500) throw invalid("limit")
        var sql = "SELECT * FROM fraud_alerts WHERE tenant_id = :t AND status IN (:statuses)"
        val params = mutableMapOf<String, Any>("t" to tenant, "statuses" to f.statuses)
        f.priority?.let {
            sql += " AND priority = :priority"
            params["priority"] = it
        }
        f.type?.let {
            sql += " AND type = :type"
            params["type"] = it
        }
        when (f.assignee) {
            null -> {}
            "none" -> sql += " AND assignee IS NULL"
            else -> {
                sql += " AND assignee = :assignee"
                params["assignee"] = f.assignee
            }
        }
        f.merchantId?.let {
            sql += " AND merchant_id = :merchant"
            params["merchant"] = it
        }
        f.from?.let {
            sql += " AND created_at >= :from"
            params["from"] = Timestamp.from(it)
        }
        f.to?.let {
            sql += " AND created_at < :to"
            params["to"] = Timestamp.from(it)
        }
        cursor?.let {
            val (priority, at, id) = decodeCursor(it)
            sql += " AND (priority, created_at, id) > (:cp, :ca, :cid)"
            params["cp"] = priority
            params["ca"] = Timestamp.from(at)
            params["cid"] = id
        }
        sql += " ORDER BY priority, created_at, id LIMIT :n"
        params["n"] = limit + 1
        val rows = jdbc.sql(sql).params(params).query { rs, _ -> rs.view() }.list()
        val page = rows.take(limit)
        val next = if (rows.size > limit) {
            page.last().let { encodeCursor(it["priority"] as String, Instant.parse(it["created_at"] as String), it["id"] as String) }
        } else {
            null
        }
        return mapOf("items" to page, "next_cursor" to next)
    }

    fun get(tenant: String, id: String): Map<String, Any?> = jdbc
        .sql("SELECT * FROM fraud_alerts WHERE id = :id AND tenant_id = :t")
        .param("id", id).param("t", tenant)
        .query { rs, _ -> rs.view() }
        .optional()
        .orElseThrow { notFound() }

    /**
     * Taking an alert (IN_REVIEW, or a new assignee) acknowledges it; ESCALATED sends it to the
     * fraud manager; CLOSED_FRAUD and CLOSED_GENUINE close it. A closed alert takes no change.
     */
    fun update(tenant: String, id: String, u: AlertUpdate, actor: String, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-alert", key, tenant, fingerprint) {
            val status = when (u.status) {
                null -> null
                "ASSIGNED" -> "IN_REVIEW"
                "CLOSED" -> throw ApiProblem(HttpStatus.BAD_REQUEST, "ALERT_OUTCOME_REQUIRED", "close as CLOSED_FRAUD or CLOSED_GENUINE")
                in UPDATABLE -> u.status
                else -> throw invalid("status")
            }
            if ((u.note?.length ?: 0) > 500) throw invalid("note")
            if (u.assignee != null && !SUBJECT.matches(u.assignee)) throw invalid("assignee")
            if (u.caseId != null && !CASE_ID.matches(u.caseId)) throw invalid("case_id")
            if (status == null && u.assignee == null && u.note == null && u.caseId == null) throw invalid("body")
            val a = jdbc.sql("SELECT * FROM fraud_alerts WHERE id = :id AND tenant_id = :t FOR UPDATE")
                .param("id", id).param("t", tenant).query { rs, _ -> rs.view() }.optional().orElseThrow { notFound() }
            if (a["closed_at"] != null) throw ApiProblem(HttpStatus.CONFLICT, "ALERT_CLOSED", "the alert is closed")
            val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val assignee = u.assignee ?: (a["assignee"] as String?) ?: actor.takeIf { status == "IN_REVIEW" }
            val next = status ?: if (u.assignee != null && a["status"] == "NEW") "IN_REVIEW" else a["status"] as String
            val acknowledged = a["acknowledged_at"] == null && (next == "IN_REVIEW" || assignee != null)
            jdbc.sql(
                """
                UPDATE fraud_alerts SET status = :s, assignee = :a, note = COALESCE(:note, note), case_id = COALESCE(:c, case_id),
                  acknowledged_at = CASE WHEN :ack THEN :now ELSE acknowledged_at END,
                  escalated_at = CASE WHEN :s = 'ESCALATED' AND escalated_at IS NULL THEN :now ELSE escalated_at END,
                  escalated_to = CASE WHEN :s = 'ESCALATED' AND escalated_to IS NULL THEN 'FRM' ELSE escalated_to END,
                  closed_at = CASE WHEN :s IN ('CLOSED_FRAUD', 'CLOSED_GENUINE') THEN CAST(:now AS TIMESTAMPTZ) END,
                  updated_at = :now
                WHERE id = :id AND tenant_id = :t
                """.trimIndent(),
            ).param("s", next).param("a", assignee).param("note", u.note).param("c", u.caseId).param("ack", acknowledged)
                .param("now", Timestamp.from(now)).param("id", id).param("t", tenant).update()
            val after = get(tenant, id)
            val payment = a["payment_id"] as String?
            event(tenant, payment ?: id, "FRAUD_ALERT_UPDATED", now, id, payment, a["priority"] as String, next, a["type"] as String)
            StoredResponse(200, mapper.writeValueAsString(after))
        }

    /**
     * The service levels (BRD "Service levels"): a P1 nobody took within 5 minutes, or any alert
     * past its resolution time, goes to the fraud manager; a P1 still open past its resolution
     * time after that goes to the head of risk. Safe to run on every pod: each move is one
     * conditional UPDATE.
     */
    fun escalate(now: Instant = clock.instant()): Int = tx.execute { escalateIn(now) }!!

    private fun escalateIn(now: Instant): Int {
        val at = Timestamp.from(now)
        val toFrm = jdbc.sql(
            """
            UPDATE fraud_alerts SET status = 'ESCALATED', escalated_at = :now, escalated_to = 'FRM', updated_at = :now
            WHERE closed_at IS NULL AND escalated_to IS NULL
              AND ((priority = 'P1' AND acknowledged_at IS NULL AND ack_due_at < :now) OR resolve_due_at < :now)
            RETURNING id, tenant_id, payment_id, priority, type
            """.trimIndent(),
        ).param("now", at).query { rs, _ -> Escalated(rs, "FRM") }.list()
        val toHead = jdbc.sql(
            """
            UPDATE fraud_alerts SET escalated_at = :now, escalated_to = 'HEAD_OF_RISK', updated_at = :now
            WHERE closed_at IS NULL AND priority = 'P1' AND escalated_to = 'FRM' AND resolve_due_at < :now
            RETURNING id, tenant_id, payment_id, priority, type
            """.trimIndent(),
        ).param("now", at).query { rs, _ -> Escalated(rs, "HEAD_OF_RISK") }.list()
        for (e in toFrm + toHead) {
            event(e.tenant, e.paymentId ?: e.id, "FRAUD_ALERT_ESCALATED", now, e.id, e.paymentId, e.priority, "ESCALATED", e.type, e.to)
        }
        return toFrm.size + toHead.size
    }

    /** A case's outcome closes its open alerts with the same outcome (ADR-0041). */
    fun closeForCase(tenant: String, caseId: String, status: String, now: Instant): Int {
        require(status == "CLOSED_FRAUD" || status == "CLOSED_GENUINE")
        val closed = jdbc.sql(
            """
            UPDATE fraud_alerts SET status = :s, closed_at = :now, updated_at = :now
            WHERE tenant_id = :t AND case_id = :c AND closed_at IS NULL
            RETURNING id, tenant_id, payment_id, priority, type
            """.trimIndent(),
        ).param("s", status).param("now", Timestamp.from(now)).param("t", tenant).param("c", caseId)
            .query { rs, _ -> Escalated(rs, "") }.list()
        for (a in closed) event(tenant, a.paymentId ?: a.id, "FRAUD_ALERT_UPDATED", now, a.id, a.paymentId, a.priority, status, a.type)
        return closed.size
    }

    /** FD-09, with the definitions of ADR-0041; the fraud reports use the same ones. */
    fun stats(tenant: String, from: Instant?, to: Instant?): Map<String, Any?> {
        val end = to ?: clock.instant()
        val start = from ?: end.minus(Duration.ofDays(30))
        if (!start.isBefore(end) || Duration.between(start, end) > Duration.ofDays(400)) throw invalid("from")
        val where = "tenant_id = :t AND created_at >= :from AND created_at < :to"

        fun q(sql: String) = jdbc.sql(sql).param("t", tenant).param("from", Timestamp.from(start)).param("to", Timestamp.from(end))

        fun counts(column: String): Map<String, Long> =
            q("SELECT $column, count(*) FROM fraud_alerts WHERE $where GROUP BY $column ORDER BY $column")
                .query { rs, _ -> rs.getString(1) to rs.getLong(2) }.list().toMap()
        val byStatus = counts("status")
        // Each payment once, however many of its alerts were confirmed: the same rule as RP-16.
        val saved = q(
            """
            SELECT currency, sum(amount) FROM (
                SELECT DISTINCT ON (payment_id) payment_id, action, amount, currency FROM fraud_alerts
                WHERE $where AND status = 'CLOSED_FRAUD' AND payment_id IS NOT NULL AND amount IS NOT NULL
                ORDER BY payment_id, created_at) AS confirmed
            WHERE action IN ('DECLINE', 'HOLD')
            GROUP BY currency ORDER BY currency
            """.trimIndent(),
        ).query { rs, _ -> mapOf("currency" to rs.getString(1), "amount" to rs.getBigDecimal(2).setScale(2).toPlainString()) }.list()
        val median = q(
            """
            SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY extract(epoch FROM closed_at - created_at))
            FROM fraud_alerts WHERE $where AND closed_at IS NOT NULL
            """.trimIndent(),
        ).query { rs, _ -> rs.getDouble(1).takeUnless { rs.wasNull() } }.optional().orElse(null)
        val breached = q(
            """
            SELECT count(*) FROM fraud_alerts WHERE $where AND (
              COALESCE(acknowledged_at, closed_at, :now) > ack_due_at OR COALESCE(closed_at, :now) > resolve_due_at)
            """.trimIndent(),
        ).param("now", Timestamp.from(clock.instant())).query(Long::class.java).single()
        return mapOf(
            "from" to start.toString(),
            "to" to end.toString(),
            "total" to byStatus.values.sum(),
            "by_type" to counts("type"),
            "by_priority" to counts("priority"),
            "open" to AlertFilter.OPEN.sumOf { byStatus[it] ?: 0L },
            "closed_fraud" to (byStatus["CLOSED_FRAUD"] ?: 0L),
            "closed_genuine" to (byStatus["CLOSED_GENUINE"] ?: 0L),
            "value_saved" to saved,
            // Whole minutes, rounded half up; null when nothing closed in the period.
            "median_minutes_to_close" to median?.let { ((it + 30) / 60).toLong() },
            "breached" to breached,
        )
    }

    /** A row an UPDATE ... RETURNING changed. */
    private class Escalated(rs: ResultSet, val to: String) {
        val id: String = rs.getString("id")
        val tenant: String = rs.getString("tenant_id")
        val paymentId: String? = rs.getString("payment_id")
        val priority: String = rs.getString("priority")
        val type: String = rs.getString("type")
    }

    private fun event(
        tenant: String,
        aggregate: String,
        type: String,
        at: Instant,
        alertId: String,
        paymentId: String?,
        priority: String,
        status: String,
        alertType: String,
        escalatedTo: String? = null,
    ) = outbox.write(
        OutboxEvent(
            "facepal.fraud.v1",
            tenant,
            aggregate,
            type,
            mapper.writeValueAsString(
                mapOf(
                    "id" to Ids.new("evt"),
                    "occurred_at" to at.toEpochMilli(),
                    "tenant_id" to tenant,
                    "traceparent" to TraceHolder.get(),
                    "type" to type,
                    "payment_id" to paymentId,
                    "alert_id" to alertId,
                    "priority" to priority,
                    "fraud_status" to status,
                    "alert_type" to alertType,
                    "escalated_to" to escalatedTo,
                ),
            ),
            TraceHolder.get(),
        ),
    )

    private fun ResultSet.view(): Map<String, Any?> {
        fun time(c: String) = getTimestamp(c)?.toInstant()?.toString()
        return mapOf(
            "id" to getString("id"),
            "type" to getString("type"),
            "priority" to getString("priority"),
            "status" to getString("status"),
            "assignee" to getString("assignee"),
            "payment_id" to getString("payment_id"),
            "created_at" to time("created_at"),
            "score" to getInt("score").takeUnless { wasNull() },
            "band" to getString("band"),
            "fraud_type" to getString("fraud_type"),
            "amount" to getBigDecimal("amount")?.setScale(2)?.toPlainString(),
            "currency" to getString("currency"),
            "merchant_id" to getString("merchant_id"),
            "device_id" to getString("device_id"),
            "watchlist_kind" to getString("watchlist_kind"),
            "ack_due_at" to time("ack_due_at"),
            "resolve_due_at" to time("resolve_due_at"),
            "acknowledged_at" to time("acknowledged_at"),
            "escalated_at" to time("escalated_at"),
            "escalated_to" to getString("escalated_to"),
            "closed_at" to time("closed_at"),
            "case_id" to getString("case_id"),
            "note" to getString("note"),
        ).filterValues { it != null }
    }

    private fun encodeCursor(priority: String, at: Instant, id: String) =
        Base64.getUrlEncoder().withoutPadding().encodeToString("$priority|${at.toEpochMilli()}|$id".toByteArray())

    private fun decodeCursor(c: String): Triple<String, Instant, String> = runCatching {
        val (p, ms, id) = String(Base64.getUrlDecoder().decode(c)).split('|', limit = 3)
        require(p in SERVICE_LEVELS && ID.matches(id))
        Triple(p, Instant.ofEpochMilli(ms.toLong()), id)
    }.getOrElse { throw invalid("cursor") }

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "ALERT_NOT_FOUND", "no such alert")

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        val STATUSES = setOf("NEW", "IN_REVIEW", "ESCALATED", "CLOSED_FRAUD", "CLOSED_GENUINE")
        val TYPES = setOf("RISK_HIGH", "RISK_CRITICAL", "FACE_CHECKS_REPEATED", "WATCHLIST_HIT")
        private val UPDATABLE = setOf("IN_REVIEW", "ESCALATED", "CLOSED_FRAUD", "CLOSED_GENUINE")
        val ID = Regex("^fa_[0-9A-HJKMNP-TV-Z]{26}$")
        val CASE_ID = Regex("^fcs_[0-9A-HJKMNP-TV-Z]{26}$")
        val SUBJECT = Regex("^[A-Za-z0-9._@:-]{1,64}$")

        /** Acknowledge within, resolve within (BRD "Service levels"). */
        val SERVICE_LEVELS = mapOf(
            "P1" to (Duration.ofMinutes(5) to Duration.ofHours(1)),
            "P2" to (Duration.ofMinutes(15) to Duration.ofHours(4)),
        )

        /** Priorities whose service level is in working hours (BRD); the others run around the clock. */
        private val WORKING_TIME = setOf("P2")
    }
}
