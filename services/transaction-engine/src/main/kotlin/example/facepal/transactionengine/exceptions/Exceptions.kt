package example.facepal.transactionengine.exceptions

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.ServiceCalendars
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.transactionengine.payments.Payment
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** Who acts, as gateway-api verified them (ADR-0026): bank user IDs and standard roles. */
data class Signer(val sub: String, val base: String?)

data class ExceptionUpdate(val owner: String? = null, val status: String? = null, val reason: String? = null, val outcome: String? = null)

/** gateway-v1 `DisputeOpen` (EX-08, ADR-0063). */
data class DisputeOpen(
    val kind: String? = null,
    val channel: String? = null,
    @com.fasterxml.jackson.annotation.JsonProperty("scheme_reference") val schemeReference: String? = null,
    val note: String? = null,
)

data class ExceptionFixRequest(val fix: String? = null, val reason: String? = null)

/**
 * The exceptions queue (BRD "Problem resolution", ADR-0028). [raise] runs inside the payment's
 * transaction; the rest serves gateway-v1 `listExceptions`, `updateException` and
 * `applyExceptionFix` for the payer's bank. Every change by a person is published as
 * `exception.updated` (status and owner; never the reason) in the same transaction (ADR-0038).
 */
@Component
class Exceptions(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val clock: Clock,
    private val outbox: Outbox,
    private val mapper: ObjectMapper,
    private val calendars: ServiceCalendars,
) {
    companion object {
        val TYPES = (1..10).map { "EX-%02d".format(it) }.toSet()
        val STATUSES = setOf("OPEN", "IN_PROGRESS", "AWAITING_APPROVAL", "RESOLVED", "WRITTEN_OFF")
        val ACTIVE = listOf("OPEN", "IN_PROGRESS", "AWAITING_APPROVAL")

        /** ISO 20022 codes that mean "something broke", not "the customer cannot pay" (EX-02). */
        val TECHNICAL = setOf("AB05", "AB06", "AB09", "FF01", "TM01", "NARR")

        /** Resolve-within (BRD "Service levels"; ADR-0028 where the BRD gives none). */
        private val DUE =
            mapOf(
                "EX-01" to Duration.ofHours(1),
                "EX-02" to Duration.ofMinutes(30),
                "EX-04" to Duration.ofHours(4),
                "EX-07" to Duration.ofHours(24),
                "EX-08" to Duration.ofDays(3),
                "EX-10" to Duration.ofHours(1),
            )
        private val DEFAULT_DUE = Duration.ofHours(4)

        /** RS-03: the fixes each type allows here; write-off for any. */
        private val FIX_TYPES = mapOf("match_reconciliation" to setOf("EX-07"), "adjust_fee" to setOf("EX-09"), "write_off" to TYPES)

        private val USER = Regex("^[A-Za-z0-9_.:@-]{1,80}$")

        /** gateway-v1 DisputeKind, DisputeChannel and DisputeOutcome (ADR-0063). */
        val DISPUTE_KINDS = setOf("unauthorised", "goods_not_received", "other")
        val DISPUTE_CHANNELS = setOf("call_centre", "branch", "bank_app", "written")
        val DISPUTE_OUTCOMES = setOf("recalled", "refunded", "chargeback", "not_upheld", "withdrawn")
        private val SCHEME_REFERENCE = Regex("^[A-Za-z0-9-]{1,40}$")

        /** Payments that took the customer's money (ADR-0063). */
        val DISPUTABLE = setOf("CREDITED", "FINAL", "REFUNDED")
        private val PAYMENT_ID = Regex("^[A-Za-z0-9_]{1,64}$")

        /** Resolve-within for the types the BRD gives in business days: the close of the nth one after today (BR-13). */
        private val BUSINESS_DAYS = mapOf("EX-07" to 1, "EX-08" to 3)

        /** A rejected or declined payment: EX-02 for a technical code, otherwise EX-03. */
        fun forReject(reasonCode: String?): String = if (reasonCode in TECHNICAL) "EX-02" else "EX-03"

        private fun bad(code: String, detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, code, detail)

        private fun conflict(code: String, detail: String): Nothing = throw ApiProblem(HttpStatus.CONFLICT, code, detail)

        private const val DISPUTE_COLUMNS =
            "d.kind AS dispute_kind, d.channel AS dispute_channel, d.scheme_reference AS dispute_scheme_reference, " +
                "d.outcome AS dispute_outcome, d.closed_at AS dispute_closed_at"
    }

    /** When an exception of [type] raised [now] is due; business days need the bank's calendar (ADR-0070). */
    private fun dueAt(tenant: String, type: String, now: Instant): Instant {
        val calendar = BUSINESS_DAYS[type]?.let { calendars.of(tenant) } ?: return now + (DUE[type] ?: DEFAULT_DUE)
        return calendar.endOfBusinessDay(now, BUSINESS_DAYS.getValue(type))
    }

    /**
     * In the caller's transaction. The new exception's ID, or null if [p] already has one of [type].
     * [reason]: a code kept on the exception, never customer data (ADR-0034: a reconciliation
     * break's kind). Without one, the history records the payment's reason code.
     */
    fun raise(p: Payment, type: String, reason: String? = null, actor: Signer? = null, key: String? = null): String? {
        require(type in TYPES)
        val now = clock.instant()
        val id = Ids.new("ex", now)
        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO exceptions (id, tenant_id, payment_id, type, status, reason, raised_at, due_at, updated_at)
                    VALUES (:id, :tenant, :payment, :type, 'OPEN', :reason, :now, :due, :now)
                    ON CONFLICT (payment_id, type) DO NOTHING
                    """.trimIndent(),
                ).param("id", id)
                .param("tenant", p.tenantId)
                .param("payment", p.id)
                .param("type", type)
                .param("reason", reason, java.sql.Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .param("due", Timestamp.from(dueAt(p.tenantId, type, now)))
                .update()
        if (inserted == 0) return null
        change(
            id, now, null, "OPEN", owner = null, fix = null, reason = reason ?: p.reasonCode,
            actor = actor?.sub, checker = null, key = key,
        )
        return id
    }

    /**
     * Checks a gateway-v1 `DisputeOpen` for a payment on [rail]; throws a 400 naming what is wrong.
     * A scheme reference is the card scheme's case number, so only a card payment has one.
     */
    fun checkDispute(d: DisputeOpen, rail: String) {
        if (d.kind !in DISPUTE_KINDS) bad("INVALID_REQUEST", "kind")
        if (d.channel !in DISPUTE_CHANNELS) bad("INVALID_REQUEST", "channel")
        if (d.note.isNullOrBlank() || d.note.length > 500) bad("INVALID_REQUEST", "note: 1 to 500 characters")
        if (d.schemeReference != null) {
            if (!SCHEME_REFERENCE.matches(d.schemeReference)) bad("INVALID_REQUEST", "scheme_reference")
            if (rail != "card") bad("SCHEME_REFERENCE_NOT_CARD", "only a card payment has a scheme reference")
        }
    }

    /** The EX-08 [paymentId] already has, if [key] opened it: the repeat of an earlier call. */
    fun disputeOpenedWith(tenant: String, paymentId: String, key: String): Map<String, Any?>? {
        val id = idOf(paymentId, "EX-08") ?: return null
        return if (replayed(id, key)) load(tenant, id) else null
    }

    /**
     * In the payment's transaction (`Payments.openDispute`): the EX-08 and its dispute, with
     * [actor] and the note as the first change. Null if the payment already has an EX-08.
     */
    fun openDispute(p: Payment, d: DisputeOpen, actor: Signer, key: String): String? {
        val id = raise(p, "EX-08", d.note, actor, key) ?: return null
        jdbc
            .sql(
                """
                INSERT INTO disputes (exception_id, tenant_id, payment_id, kind, channel, scheme_reference, opened_at)
                VALUES (:id, :tenant, :payment, :kind, :channel, :scheme, :now)
                """.trimIndent(),
            ).param("id", id)
            .param("tenant", p.tenantId)
            .param("payment", p.id)
            .param("kind", d.kind)
            .param("channel", d.channel)
            .param("scheme", d.schemeReference, java.sql.Types.VARCHAR)
            .param("now", Timestamp.from(clock.instant()))
            .update()
        return id
    }

    /** The exception as gateway-v1 `ExceptionItem` gives it. */
    fun get(tenant: String, id: String): Map<String, Any?> = load(tenant, id)

    /**
     * In the caller's transaction: closes [paymentId]'s open exception of [type] because the engine
     * applied [fix] that [actor] and [checker] approved (EX-02 retry, ADR-0047). RS-08 keeps the change.
     */
    fun resolveByFix(paymentId: String, type: String, fix: String, actor: Signer, checker: Signer, key: String) {
        val id = idOf(paymentId, type) ?: return
        val tenant = jdbc.sql("SELECT tenant_id FROM exceptions WHERE id = :id").param("id", id).query(String::class.java).single()
        val e = lock(tenant, id)
        if (e.status == "RESOLVED" || e.status == "WRITTEN_OFF") return
        save(tenant, e, "RESOLVED", e.owner, "RETRY_SENT", fix, actor, checker, key)
    }

    /** In the caller's transaction: opens again a resolved exception the payment raises once more. */
    fun reopen(p: Payment, type: String): String? {
        val id = idOf(p.id, type) ?: return null
        val e = lock(p.tenantId, id)
        if (e.status != "RESOLVED") return null
        val now = clock.instant()
        jdbc
            .sql("UPDATE exceptions SET status = 'OPEN', due_at = :due, updated_at = :now WHERE id = :id")
            .param("due", Timestamp.from(dueAt(p.tenantId, type, now)))
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update()
        change(id, now, "RESOLVED", "OPEN", owner = e.owner, fix = null, reason = p.reasonCode, actor = null, checker = null, key = null)
        return id
    }

    /** The ID of [paymentId]'s exception of [type], if it has one. */
    fun idOf(paymentId: String, type: String): String? = jdbc
        .sql("SELECT id FROM exceptions WHERE payment_id = :payment AND type = :type")
        .param("payment", paymentId)
        .param("type", type)
        .query(String::class.java)
        .optional()
        .orElse(null)

    fun list(
        tenant: String,
        statuses: List<String>,
        types: List<String>,
        paymentId: String?,
        limit: Int,
        cursor: String?,
    ): Map<String, Any?> {
        if (statuses.any { it !in STATUSES }) bad("INVALID_REQUEST", "status")
        if (types.any { it !in TYPES }) bad("INVALID_REQUEST", "type")
        if (paymentId != null && !PAYMENT_ID.matches(paymentId)) bad("INVALID_REQUEST", "payment_id")
        if (limit !in 1..200) bad("INVALID_REQUEST", "limit")
        val after = cursor?.let { decode(it) }
        val wanted = statuses.ifEmpty { ACTIVE }
        var sql =
            "SELECT e.*, p.amount, p.currency, p.status AS payment_status, p.reason_code AS payment_reason, $DISPUTE_COLUMNS " +
                "FROM exceptions e JOIN payments p ON p.id = e.payment_id LEFT JOIN disputes d ON d.exception_id = e.id " +
                "WHERE e.tenant_id = :tenant AND e.status IN (:statuses)"
        if (types.isNotEmpty()) sql += " AND e.type IN (:types)"
        if (paymentId != null) sql += " AND e.payment_id = :payment"
        if (after != null) sql += " AND (e.due_at, e.id) > (:afterDue, :afterId)"
        sql += " ORDER BY e.due_at, e.id LIMIT :limit"
        var q = jdbc.sql(sql).param("tenant", tenant).param("statuses", wanted).param("limit", limit + 1)
        if (types.isNotEmpty()) q = q.param("types", types)
        if (paymentId != null) q = q.param("payment", paymentId)
        if (after != null) q = q.param("afterDue", Timestamp.from(after.first)).param("afterId", after.second)
        val rows = q.query { rs, _ -> row(rs) }.list()
        val page = rows.take(limit)
        val history = history(page.map { it.id })
        val next = if (rows.size > limit) page.last().let { encode(it.dueAt, it.id) } else null
        return mapOf("items" to page.map { it.json(history[it.id].orEmpty()) }, "next_cursor" to next)
    }

    /** gateway-v1 updateException: owner, IN_PROGRESS or RESOLVED, by one person (ADR-0028). */
    fun update(tenant: String, id: String, u: ExceptionUpdate, actor: Signer, key: String): Map<String, Any?> = tx.execute {
        val e = lock(tenant, id)
        if (replayed(e.id, key)) return@execute load(tenant, id)
        if (u.status == "WRITTEN_OFF") conflict("FIX_NEEDS_APPROVAL", "writing off needs a checker: applyExceptionFix")
        if (u.status != null && u.status !in setOf("IN_PROGRESS", "RESOLVED")) bad("INVALID_REQUEST", "status")
        if (u.owner != null && !USER.matches(u.owner)) bad("INVALID_REQUEST", "owner")
        if (u.reason != null && u.reason.length > 500) bad("INVALID_REQUEST", "reason")
        if (u.owner == null && u.status == null) bad("INVALID_REQUEST", "nothing to change")
        // ADR-0063: an outcome closes a dispute; only resolving an EX-08 takes one, and it must.
        if (u.outcome != null && (u.outcome !in DISPUTE_OUTCOMES || e.type != "EX-08" || u.status != "RESOLVED")) {
            bad("INVALID_REQUEST", "outcome")
        }
        if (e.status == "RESOLVED" || e.status == "WRITTEN_OFF") conflict("EXCEPTION_CLOSED", "the exception is closed")
        if (e.type == "EX-08" &&
            u.status == "RESOLVED" &&
            u.outcome == null
        ) {
            bad("OUTCOME_REQUIRED", "a dispute is resolved with an outcome")
        }
        val status = u.status ?: e.status
        if (status != e.status && u.reason.isNullOrBlank()) bad("REASON_REQUIRED", "a status change needs a reason (RS-08)")
        save(
            tenant, e, status, u.owner ?: e.owner,
            u.reason?.takeIf {
                it.isNotBlank()
            } ?: e.reason,
            fix = null, actor, checker = null, key, outcome = u.outcome,
        )
        load(tenant, id)
    }!!

    /**
     * gateway-v1 applyExceptionFix: a fix that can move money, or a write-off, maker and checker.
     * [apply] carries out the fix on the payment (`adjust_fee` bills it again, ADR-0036) in the
     * same transaction, once: a replay does not call it, and its refusal changes nothing.
     */
    fun fix(
        tenant: String,
        id: String,
        f: ExceptionFixRequest,
        actor: Signer,
        checker: Signer?,
        key: String,
        apply: (fix: String, paymentId: String) -> Unit = { _, _ -> },
    ): Map<String, Any?> = tx.execute {
        if (checker == null) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "this fix needs a second person")
        if (checker.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "SAME_PERSON", "the checker cannot be the maker (BR-09)")
        val e = lock(tenant, id)
        if (replayed(e.id, key)) return@execute load(tenant, id)
        val allowed = FIX_TYPES[f.fix] ?: bad("INVALID_REQUEST", "fix")
        if (f.reason.isNullOrBlank()) bad("REASON_REQUIRED", "a fix needs a reason (RS-08)")
        if (f.reason.length > 500) bad("INVALID_REQUEST", "reason")
        if (e.type !in allowed) conflict("FIX_NOT_ALLOWED", "${f.fix} does not fix ${e.type} (RS-03)")
        if (f.fix == "write_off" && (actor.base != "SUP" || checker.base != "SUP")) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "ROLE_NOT_PERMITTED", "a write-off is made and checked by supervisors")
        }
        if (e.status == "RESOLVED" || e.status == "WRITTEN_OFF") conflict("EXCEPTION_CLOSED", "the exception is closed")
        apply(f.fix!!, e.paymentId)
        val status = if (f.fix == "write_off") "WRITTEN_OFF" else "RESOLVED"
        save(tenant, e, status, e.owner, f.reason, f.fix, actor, checker, key)
        load(tenant, id)
    }!!

    // ---- storage -----------------------------------------------------------------------------

    private data class Row(
        val id: String,
        val type: String,
        val paymentId: String,
        val status: String,
        val owner: String?,
        val reason: String?,
        val fixes: List<String>,
        val raisedAt: Instant,
        val dueAt: Instant,
        val updatedAt: Instant,
        val amount: String?,
        val currency: String?,
        val paymentStatus: String?,
        val paymentReason: String?,
        val dispute: Map<String, Any?>?,
    ) {
        fun json(history: List<Map<String, Any?>>): Map<String, Any?> = linkedMapOf(
            "id" to id,
            "type" to type,
            "payment_id" to paymentId,
            "status" to status,
            "owner" to owner,
            "reason" to reason,
            "due_at" to dueAt.toString(),
            "raised_at" to raisedAt.toString(),
            "updated_at" to updatedAt.toString(),
            "fixes_applied" to fixes,
            "amount" to amount,
            "currency" to currency,
            "payment_status" to paymentStatus,
            "payment_reason_code" to paymentReason,
            "history" to history,
            "dispute" to dispute,
        ).filterValues { it != null }
    }

    private fun row(rs: ResultSet) = Row(
        id = rs.getString("id"),
        type = rs.getString("type"),
        paymentId = rs.getString("payment_id"),
        status = rs.getString("status"),
        owner = rs.getString("owner"),
        reason = rs.getString("reason"),
        fixes = rs.getString("fixes_applied").split(",").filter { it.isNotEmpty() },
        raisedAt = rs.getTimestamp("raised_at").toInstant(),
        dueAt = rs.getTimestamp("due_at").toInstant(),
        updatedAt = rs.getTimestamp("updated_at").toInstant(),
        amount = rs.getString("amount"),
        currency = rs.getString("currency"),
        paymentStatus = rs.getString("payment_status"),
        paymentReason = rs.getString("payment_reason"),
        dispute = rs.getString("dispute_kind")?.let { disputeJson(rs) },
    )

    private fun disputeJson(rs: ResultSet): Map<String, Any?> = linkedMapOf(
        "kind" to rs.getString("dispute_kind"),
        "channel" to rs.getString("dispute_channel"),
        "scheme_reference" to rs.getString("dispute_scheme_reference"),
        "outcome" to rs.getString("dispute_outcome"),
        "closed_at" to rs.getTimestamp("dispute_closed_at")?.toInstant()?.toString(),
    ).filterValues { it != null }

    /** The dispute of EX-08 [exceptionId], as `ExceptionItem.dispute` gives it. */
    private fun disputeOf(exceptionId: String): Map<String, Any?>? = jdbc
        .sql("SELECT $DISPUTE_COLUMNS FROM disputes d WHERE d.exception_id = :id")
        .param("id", exceptionId)
        .query { rs, _ -> disputeJson(rs) }
        .optional()
        .orElse(null)

    private fun lock(tenant: String, id: String): Row = jdbc
        .sql(
            "SELECT e.*, NULL AS amount, NULL AS currency, NULL AS payment_status, NULL AS payment_reason, NULL AS dispute_kind " +
                "FROM exceptions e WHERE e.id = :id AND e.tenant_id = :tenant FOR UPDATE",
        ).param("id", id)
        .param("tenant", tenant)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "EXCEPTION_NOT_FOUND", "no such exception") }

    private fun load(tenant: String, id: String): Map<String, Any?> {
        val r =
            jdbc
                .sql(
                    "SELECT e.*, p.amount, p.currency, p.status AS payment_status, p.reason_code AS payment_reason, $DISPUTE_COLUMNS " +
                        "FROM exceptions e JOIN payments p ON p.id = e.payment_id LEFT JOIN disputes d ON d.exception_id = e.id " +
                        "WHERE e.id = :id AND e.tenant_id = :tenant",
                ).param("id", id)
                .param("tenant", tenant)
                .query { rs, _ -> row(rs) }
                .single()
        return r.json(history(listOf(id))[id].orEmpty())
    }

    private fun replayed(exceptionId: String, key: String): Boolean = jdbc
        .sql("SELECT COUNT(*) FROM exception_changes WHERE exception_id = :id AND idempotency_key = :key")
        .param("id", exceptionId)
        .param("key", key)
        .query(Int::class.java)
        .single() > 0

    private fun save(
        tenant: String,
        e: Row,
        status: String,
        owner: String?,
        reason: String?,
        fix: String?,
        actor: Signer,
        checker: Signer?,
        key: String,
        outcome: String? = null,
    ) {
        val now = clock.instant()
        val fixes = if (fix == null) e.fixes else e.fixes + fix
        if (e.type == "EX-08" && (status == "RESOLVED" || status == "WRITTEN_OFF")) {
            jdbc
                .sql("UPDATE disputes SET outcome = :outcome, closed_at = :now WHERE exception_id = :id")
                .param("outcome", outcome, java.sql.Types.VARCHAR)
                .param("now", Timestamp.from(now))
                .param("id", e.id)
                .update()
        }
        val dispute = if (e.type == "EX-08") disputeOf(e.id) else null
        jdbc
            .sql(
                "UPDATE exceptions SET status = :status, owner = :owner, reason = :reason, fixes_applied = :fixes, " +
                    "updated_at = :now WHERE id = :id",
            ).param("status", status)
            .param("owner", owner)
            .param("reason", reason)
            .param("fixes", fixes.joinToString(","))
            .param("now", Timestamp.from(now))
            .param("id", e.id)
            .update()
        change(e.id, now, e.status, status, owner, fix, reason, actor.sub, checker?.sub, key)
        val payload =
            linkedMapOf(
                "id" to Ids.new("evt", now),
                "occurred_at" to now.toEpochMilli(),
                "tenant_id" to tenant,
                "traceparent" to TraceHolder.get(),
                "type" to "EXCEPTION_UPDATED",
                "payment_id" to e.paymentId,
                "exception_id" to e.id,
                "exception_type" to e.type,
                "exception_status" to status,
                "owner" to owner,
                "dispute_kind" to dispute?.get("kind"),
                "dispute_outcome" to dispute?.get("outcome"),
            )
        outbox.write(OutboxEvent("facepal.exception.v1", tenant, e.paymentId, "EXCEPTION_UPDATED", mapper.writeValueAsString(payload)))
    }

    private fun change(
        id: String,
        at: Instant,
        before: String?,
        after: String,
        owner: String?,
        fix: String?,
        reason: String?,
        actor: String?,
        checker: String?,
        key: String?,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO exception_changes
                    (id, exception_id, seq, at, before_status, after_status, owner, fix, reason, actor_sub, checker_sub, idempotency_key)
                VALUES (:cid, :id, (SELECT COALESCE(MAX(seq), 0) + 1 FROM exception_changes WHERE exception_id = :id),
                        :at, :before, :after, :owner, :fix, :reason, :actor, :checker, :key)
                """.trimIndent(),
            ).param("cid", Ids.new("exc", at))
            .param("id", id)
            .param("at", Timestamp.from(at))
            .param("before", before, java.sql.Types.VARCHAR)
            .param("after", after)
            .param("owner", owner, java.sql.Types.VARCHAR)
            .param("fix", fix, java.sql.Types.VARCHAR)
            .param("reason", reason, java.sql.Types.VARCHAR)
            .param("actor", actor, java.sql.Types.VARCHAR)
            .param("checker", checker, java.sql.Types.VARCHAR)
            .param("key", key, java.sql.Types.VARCHAR)
            .update()
    }

    private fun history(ids: List<String>): Map<String, List<Map<String, Any?>>> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .sql("SELECT * FROM exception_changes WHERE exception_id IN (:ids) ORDER BY exception_id, seq")
            .param("ids", ids)
            .query { rs, _ ->
                rs.getString("exception_id") to
                    linkedMapOf<String, Any?>(
                        "at" to rs.getTimestamp("at").toInstant().toString(),
                        "before_status" to rs.getString("before_status"),
                        "after_status" to rs.getString("after_status"),
                        "owner" to rs.getString("owner"),
                        "fix" to rs.getString("fix"),
                        "reason" to rs.getString("reason"),
                        "actor" to rs.getString("actor_sub"),
                        "checker" to rs.getString("checker_sub"),
                    ).filterValues { it != null }
            }.list()
            .groupBy({ it.first }, { it.second })
    }

    private fun encode(due: Instant, id: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString("${due.toEpochMilli()}|${due.nano % 1_000_000}|$id".toByteArray())

    private fun decode(cursor: String): Pair<Instant, String> = runCatching {
        val (ms, nanos, id) = String(Base64.getUrlDecoder().decode(cursor)).split("|", limit = 3)
        require(PAYMENT_ID.matches(id))
        Instant.ofEpochMilli(ms.toLong()).plusNanos(nanos.toLong()) to id
    }.getOrElse { bad("INVALID_REQUEST", "cursor") }
}
