package example.facepal.transactionengine.gateway

import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.refunds.Refunds
import example.facepal.transactionengine.state.State
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.math.RoundingMode
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.util.Base64

/**
 * The dashboard's reads of the payer's bank's payments (gateway-v1 through gateway-api,
 * ADR-0026, ADR-0027). Read-only: it never touches the state machine and never returns the
 * account reference. Every query is bound to the bank in X-FacePal-Tenant.
 */
@Component
class GatewayReads(private val jdbc: JdbcClient, private val clock: Clock) {
    data class Search(
        val q: String? = null,
        val statuses: List<String> = emptyList(),
        val merchantId: String? = null,
        /** CU-05 (ADR-0043): the customer's devices, as the FPID vault lists them; at most 20. */
        val deviceIds: List<String> = emptyList(),
        val amountMin: String? = null,
        val amountMax: String? = null,
        val from: String? = null,
        val to: String? = null,
        val limit: Int = 50,
        val cursor: String? = null,
    )

    fun search(tenant: String, s: Search): Map<String, Any?> {
        if (s.limit !in 1..500) bad("limit is 1 to 500")
        val where = mutableListOf("tenant_id = :tenant")
        val params = mutableMapOf<String, Any?>("tenant" to tenant)
        s.q?.let {
            if (it.isEmpty() || it.length > 64) bad("q is 1 to 64 characters")
            where += "(id = :q OR end_to_end_id = :q)"
            params["q"] = it
        }
        if (s.statuses.isNotEmpty()) {
            val known = State.entries.map { it.name }.toSet()
            s.statuses.firstOrNull { it !in known }?.let { bad("unknown status $it") }
            where += "status IN (:statuses)"
            params["statuses"] = s.statuses
        }
        s.merchantId?.let {
            where += "merchant_id = :merchant"
            params["merchant"] = it
        }
        if (s.deviceIds.isNotEmpty()) {
            if (s.deviceIds.size > 20 || s.deviceIds.any { it.length > 80 }) bad("device_id is at most 20 device IDs")
            where += "device_id IN (:devices)"
            params["devices"] = s.deviceIds
        }
        s.amountMin?.let {
            where += "CAST(amount AS NUMERIC) >= :amin"
            params["amin"] = amount(it)
        }
        s.amountMax?.let {
            where += "CAST(amount AS NUMERIC) <= :amax"
            params["amax"] = amount(it)
        }
        s.from?.let {
            where += "created_at >= :from"
            params["from"] = Timestamp.from(instant(it, "from"))
        }
        s.to?.let {
            where += "created_at < :to"
            params["to"] = Timestamp.from(instant(it, "to"))
        }
        s.cursor?.let {
            val (at, id) = cursor(it)
            where += "(created_at < :cat OR (created_at = :cat AND id < :cid))"
            params["cat"] = Timestamp.from(at)
            params["cid"] = id
        }
        val rows =
            jdbc
                .sql("SELECT * FROM payments WHERE ${where.joinToString(" AND ")} ORDER BY created_at DESC, id DESC LIMIT :lim")
                .params(params + ("lim" to s.limit + 1))
                .query { rs, _ -> row(rs) }
                .list()
        val page = rows.take(s.limit)
        val next = if (rows.size > s.limit) page.last().let { cursorOf(it.createdAt, it.id) } else null
        return mapOf("items" to page.map { summary(it) }, "next_cursor" to next)
    }

    fun detail(tenant: String, id: String): Map<String, Any?> {
        val p = load(tenant, id)
        val fee =
            jdbc
                .sql("SELECT fee FROM payment_fees WHERE payment_id = :id")
                .param("id", id)
                .query(String::class.java)
                .optional()
                .orElse(null)
        return summary(p) +
            linkedMapOf(
                "fee" to fee,
                "funding_source_type" to if (p.rail == "card") "card_token" else "account",
                "terminal_id" to p.terminalId,
                "reason_code" to p.reasonCode,
                "station" to station(p.status, previousOf(p)),
                "risk_band" to p.riskBand,
                "updated_at" to p.updatedAt.toString(),
                "recall_until" to recallUntil(p)?.toString(),
                "retry_until" to p.retryUntil?.takeIf { p.status == State.REJECTED && clock.instant().isBefore(it) }?.toString(),
            ).filterValues { it != null } +
            linkedMapOf(
                "recalls" to
                    jdbc
                        .sql("SELECT * FROM recalls WHERE payment_id = :id ORDER BY requested_at DESC, id DESC LIMIT 20")
                        .param("id", id)
                        .query { rs, _ -> Recalls.view(Recalls.row(rs)) }
                        .list(),
                "refunds" to
                    jdbc
                        .sql(
                            "SELECT id, payment_id, status, amount, currency FROM refunds WHERE payment_id = :id ORDER BY created_at, id LIMIT 50",
                        )
                        .param("id", id)
                        .query { rs, _ ->
                            linkedMapOf(
                                "id" to rs.getString("id"),
                                "payment_id" to rs.getString("payment_id"),
                                "status" to Refunds.publicStatus(rs.getString("status")),
                                "amount" to rs.getString("amount"),
                                "currency" to rs.getString("currency"),
                            )
                        }.list(),
            )
    }

    /** RS-06, BR-05: while a credited account payment may still be recalled, until when. */
    private fun recallUntil(p: Row): Instant? {
        if (p.rail != "bank" || (p.status != State.CREDITED && p.status != State.FINAL)) return null
        val credited =
            jdbc
                .sql("SELECT min(at) FROM payment_transitions WHERE payment_id = :id AND to_status = 'CREDITED'")
                .param("id", p.id)
                .query { rs, _ -> rs.getTimestamp(1)?.toInstant() }
                .optional()
                .orElse(null) ?: return null
        return (credited + Recalls.WINDOW).takeIf { clock.instant().isBefore(it) }
    }

    fun journey(tenant: String, id: String, limit: Int = 500, cursor: String? = null): Map<String, Any?> {
        if (limit !in 1..500) bad("limit is 1 to 500")
        load(tenant, id)
        val transitions =
            jdbc
                .sql("SELECT seq, from_status, to_status, at FROM payment_transitions WHERE payment_id = :id ORDER BY seq")
                .param("id", id)
                .query { rs, _ -> Transition(rs.getInt(1), rs.getString(2), rs.getString(3), rs.getTimestamp(4).toInstant()) }
                .list()
        val events = mutableListOf<Map<String, Any?>>()
        var previous: Instant? = null
        for (t in transitions) {
            for ((n, step) in steps(t).withIndex()) {
                events +=
                    linkedMapOf(
                        "id" to "jev_${id.removePrefix("pay_")}_${t.seq}_$n",
                        "type" to step.first,
                        "occurred_at" to t.at.toString(),
                        "station" to step.second,
                        "duration_ms" to (previous?.let { Duration.between(it, t.at).toMillis() } ?: 0L),
                        "status" to t.to,
                    )
                previous = t.at
            }
        }
        val start = cursor?.let { it.toIntOrNull()?.takeIf { n -> n in 0..events.size } ?: bad("bad cursor") } ?: 0
        val page = events.drop(start).take(limit)
        val next = (start + page.size).takeIf { it < events.size }?.toString()
        return mapOf("items" to page, "next_cursor" to next)
    }

    fun stats(tenant: String, period: String, from: String?, to: String?, timeZone: String): Map<String, Any?> {
        val zone = try {
            ZoneId.of(timeZone)
        } catch (e: DateTimeException) {
            bad("unknown time zone")
        }
        val now = clock.instant()
        val today = LocalDate.ofInstant(now, zone).atStartOfDay(zone).toInstant()
        val (start, end) =
            when (period) {
                "15m" -> now.minus(Duration.ofMinutes(15)) to now
                "1h" -> now.minus(Duration.ofHours(1)) to now
                "today" -> today to now
                "yesterday" -> LocalDate.ofInstant(now, zone).minusDays(1).atStartOfDay(zone).toInstant() to today
                "7d" -> now.minus(Duration.ofDays(7)) to now
                "30d" -> now.minus(Duration.ofDays(30)) to now
                "custom" -> {
                    if (from == null || to == null) bad("custom needs from and to")
                    instant(from, "from") to instant(to, "to")
                }
                else -> bad("unknown period")
            }
        if (!end.isAfter(start) || Duration.between(start, end) > Duration.ofDays(400)) bad("the period is empty or over 400 days")
        val unit = if (Duration.between(start, end) <= Duration.ofHours(1)) ChronoUnit.MINUTES else ChronoUnit.HOURS
        val rows =
            jdbc
                .sql(
                    """
                    SELECT created_at, status, amount, currency FROM payments
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end
                    """.trimIndent(),
                ).param("tenant", tenant)
                .param("start", Timestamp.from(start))
                .param("end", Timestamp.from(end))
                .query { rs, _ ->
                    StatRow(rs.getTimestamp(1).toInstant(), State.valueOf(rs.getString(2)), BigDecimal(rs.getString(3)), rs.getString(4))
                }
                .list()
        // One currency per figure: the bank's main currency, the one most of its payments use.
        val currency = rows.groupingBy { it.currency }.eachCount().maxByOrNull { it.value }?.key ?: "ILS"
        val approved = rows.filter { it.status in APPROVED }
        val buckets = generateSequence(start.truncatedTo(unit)) { it.plus(1, unit) }.takeWhile { it.isBefore(end) }.toList()
        val byBucket = rows.groupBy { it.at.truncatedTo(unit) }
        return mapOf(
            "period" to period,
            "totals" to
                mapOf(
                    "count" to rows.size,
                    "approved" to approved.size,
                    "declined" to rows.count { it.status in DECLINED },
                    "value" to money(approved.filter { it.currency == currency }),
                    "currency" to currency,
                ),
            "series" to
                buckets.map { b ->
                    val inBucket = byBucket[b].orEmpty()
                    mapOf(
                        "bucket" to b.toString(),
                        "count" to inBucket.size,
                        "value" to money(inBucket.filter { it.status in APPROVED && it.currency == currency }),
                    )
                },
        )
    }

    // ---- Journey mapping (ADR-0027) ----------------------------------------------------------

    private data class Transition(val seq: Int, val from: String?, val to: String, val at: Instant)

    private fun steps(t: Transition): List<Pair<String, String>> = when (t.to) {
        "CREATED" -> listOf("approval.signed" to "gateway")
        "HELD" -> listOf("risk.held" to "gateway")
        "AUTHORISED" -> listOf("risk.scored" to "gateway")
        "SUBMITTED" -> listOf((if (t.from == "SUBMITTED") "payment.resubmitted" else "payment.submitted_to_bank") to "bank")
        "SENT" -> listOf("bank.accepted" to "bank", "iburaq.sent" to "iburaq")
        "UNKNOWN" -> listOf("iburaq.status_unknown" to "iburaq")
        "CREDITED" -> listOf("iburaq.accepted" to "merchant", "merchant.credited" to "settled")
        "FINAL" -> listOf("payment.final" to "settled")
        else -> listOf("payment.${t.to.lowercase()}" to station(State.valueOf(t.to), t.from?.let { State.valueOf(it) }))
    }

    /** Where a payment is now; a payment that stopped stays at the station that stopped it. */
    private fun station(s: State, from: State?): String = when (s) {
        State.CREATED, State.HELD, State.AUTHORISED, State.EXPIRED, State.CANCELLED -> "gateway"
        State.SUBMITTED -> "bank"
        State.SENT, State.UNKNOWN, State.REJECTED -> "iburaq"
        State.CREDITED, State.FINAL, State.REFUNDED -> "settled"
        State.DECLINED -> if (from == State.SUBMITTED) "bank" else "gateway"
    }

    private fun previousOf(p: Row): State? = jdbc
        .sql("SELECT from_status FROM payment_transitions WHERE payment_id = :id ORDER BY seq DESC LIMIT 1")
        .param("id", p.id)
        .query(String::class.java)
        .optional()
        .orElse(null)
        ?.let { State.valueOf(it) }

    // ---- Rows ----------------------------------------------------------------------------------

    private data class Row(
        val id: String,
        val endToEndId: String,
        val status: State,
        val amount: String,
        val currency: String,
        val merchantId: String,
        val terminalId: String,
        val reasonCode: String?,
        val riskBand: String?,
        val rail: String,
        val createdAt: Instant,
        val updatedAt: Instant,
        val retryUntil: Instant?,
    )

    private data class StatRow(val at: Instant, val status: State, val amount: BigDecimal, val currency: String)

    private fun row(rs: ResultSet) = Row(
        id = rs.getString("id"),
        endToEndId = rs.getString("end_to_end_id"),
        status = State.valueOf(rs.getString("status")),
        amount = rs.getString("amount"),
        currency = rs.getString("currency"),
        merchantId = rs.getString("merchant_id"),
        terminalId = rs.getString("terminal_id"),
        reasonCode = rs.getString("reason_code"),
        riskBand = rs.getString("risk_band"),
        rail = rs.getString("rail"),
        createdAt = rs.getTimestamp("created_at").toInstant(),
        updatedAt = rs.getTimestamp("updated_at").toInstant(),
        retryUntil = rs.getTimestamp("retry_until")?.toInstant(),
    )

    private fun load(tenant: String, id: String): Row = jdbc
        .sql("SELECT * FROM payments WHERE id = :id AND tenant_id = :tenant")
        .param("id", id)
        .param("tenant", tenant)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment") }

    /** FD-03: payments held for the bank's decision, the hold ending soonest first (BR-06 declines at the end). */
    fun held(tenant: String, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..200) bad("limit is 1 to 200")
        val after = cursor?.let { cursor(it) }
        val rows = jdbc
            .sql(
                """
                SELECT id, amount, currency, merchant_id, risk_band, updated_at, next_action_at FROM payments
                WHERE tenant_id = :tenant AND status = 'HELD' AND next_action_at IS NOT NULL
                  AND (CAST(:at AS TIMESTAMPTZ) IS NULL OR (next_action_at, id) > (:at, :after))
                ORDER BY next_action_at, id LIMIT :n
                """.trimIndent(),
            ).param("tenant", tenant)
            .param("at", after?.first?.let(Timestamp::from), java.sql.Types.TIMESTAMP)
            .param("after", after?.second ?: "", java.sql.Types.VARCHAR)
            .param("n", limit + 1)
            .query { rs, _ ->
                val until = rs.getTimestamp("next_action_at").toInstant()
                until to linkedMapOf(
                    "payment_id" to rs.getString("id"),
                    "amount" to rs.getString("amount"),
                    "currency" to rs.getString("currency"),
                    "merchant_id" to rs.getString("merchant_id"),
                    "risk_band" to rs.getString("risk_band"),
                    "held_at" to rs.getTimestamp("updated_at").toInstant().toString(),
                    "hold_until" to until.toString(),
                ).filterValues { it != null }
            }.list()
        val page = rows.take(limit)
        val next = if (rows.size > limit) page.last().let { (at, v) -> cursorOf(at, v["payment_id"] as String) } else null
        return mapOf("items" to page.map { it.second }, "next_cursor" to next)
    }

    private fun summary(p: Row): Map<String, Any?> = linkedMapOf(
        "id" to p.id,
        "end_to_end_id" to p.endToEndId,
        "status" to p.status.name,
        "amount" to p.amount,
        "currency" to p.currency,
        "merchant_id" to p.merchantId,
        "created_at" to p.createdAt.toString(),
    )

    private companion object {
        val APPROVED = setOf(State.CREDITED, State.FINAL, State.REFUNDED)
        val DECLINED = setOf(State.DECLINED, State.REJECTED)
        val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")

        fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

        fun amount(s: String): BigDecimal = if (AMOUNT.matches(s)) BigDecimal(s) else bad("amounts are decimal strings like 87.50")

        fun instant(s: String, name: String): Instant = try {
            Instant.parse(s)
        } catch (e: DateTimeParseException) {
            bad("$name is an ISO 8601 time")
        }

        fun money(rows: List<StatRow>): String = rows.fold(BigDecimal.ZERO) { a, r ->
            a + r.amount
        }.setScale(2, RoundingMode.UNNECESSARY).toPlainString()

        fun cursorOf(at: Instant, id: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString("${at.toEpochMilli()}|${at.nano % 1_000_000}|$id".toByteArray())

        fun cursor(s: String): Pair<Instant, String> = try {
            val (ms, nanos, id) = String(Base64.getUrlDecoder().decode(s)).split("|", limit = 3)
            Instant.ofEpochMilli(ms.toLong()).plusNanos(nanos.toLong()) to id
        } catch (e: Exception) {
            bad("bad cursor")
        }
    }
}
