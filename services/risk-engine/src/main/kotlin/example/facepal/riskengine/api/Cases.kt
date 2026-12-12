package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64

/** Customers (FPID), devices and merchants; never a name or an account (ADR-0041). */
data class Parties(
    val fpids: List<String> = emptyList(),
    val deviceIds: List<String> = emptyList(),
    val merchantIds: List<String> = emptyList(),
) {
    fun isEmpty() = fpids.isEmpty() && deviceIds.isEmpty() && merchantIds.isEmpty()

    fun rows(): List<Pair<String, String>> =
        fpids.map { "fpid" to it } + deviceIds.map { "device" to it } + merchantIds.map { "merchant" to it }

    fun view(): Map<String, List<String>> = mapOf("fpids" to fpids, "device_ids" to deviceIds, "merchant_ids" to merchantIds)
}

data class Evidence(val name: String, val reference: String, val sha256: String)

data class CaseCreate(
    val paymentIds: List<String>,
    val note: String? = null,
    val title: String? = null,
    val alertIds: List<String> = emptyList(),
)

data class CaseUpdate(val status: String? = null, val closureReason: String? = null, val note: String? = null)

data class CaseEntryCreate(
    val kind: String,
    val text: String? = null,
    val taskId: String? = null,
    val evidence: Evidence? = null,
    val paymentIds: List<String> = emptyList(),
    val parties: Parties? = null,
)

/** The signed acting user (and checker) gateway-api forwarded: subject and base role. */
data class Signed(val sub: String, val base: String?)

/**
 * Fraud cases (FD-04 to FD-06, FD-10, ADR-0041). A case groups 1 to 500 payments with the
 * parties linked to them and keeps a timeline. Closing as fraud needs a checker (FRM or CMP);
 * only a fraud manager reopens. Confirming fraud closes the case's open alerts as fraud, and a
 * case closed as genuine closes them as genuine, so the statistics follow the investigation.
 */
class Cases(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val alerts: Alerts,
) {
    fun create(tenant: String, c: CaseCreate, actor: Signed, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-case", key, tenant, fingerprint) {
            val payments = c.paymentIds.distinct()
            if (payments.isEmpty() || payments.size > MAX_PAYMENTS || payments.any { !RiskController.PAYMENT.matches(it) }) {
                throw invalid("payment_ids")
            }
            if (c.alertIds.size > 50 || c.alertIds.any { !Alerts.ID.matches(it) }) throw invalid("alert_ids")
            if ((c.title?.length ?: 0) > 120) throw invalid("title")
            if ((c.note?.length ?: 0) > 1000) throw invalid("note")
            val now = now()
            val id = Ids.new("fcs", now)
            val named = c.alertIds.distinct()
            if (named.isNotEmpty()) {
                val found = jdbc.sql("SELECT id, case_id FROM fraud_alerts WHERE tenant_id = :t AND id IN (:ids) FOR UPDATE")
                    .param("t", tenant).param("ids", named).query { rs, _ -> rs.getString(1) to rs.getString(2) }.list()
                if (found.size != named.size) throw ApiProblem(HttpStatus.NOT_FOUND, "ALERT_NOT_FOUND", "no such alert")
                if (found.any { it.second != null }) throw ApiProblem(HttpStatus.CONFLICT, "ALERT_IN_CASE", "an alert is in another case")
            }
            jdbc.sql(
                """
                INSERT INTO fraud_cases (id, tenant_id, title, status, created_by, created_at, updated_at)
                VALUES (:id, :t, :title, 'OPEN', :by, :now, :now)
                """.trimIndent(),
            ).param("id", id).param("t", tenant).param("title", c.title).param("by", actor.sub).param("now", Timestamp.from(now)).update()
            if (named.isNotEmpty()) {
                jdbc.sql("UPDATE fraud_alerts SET case_id = :c, updated_at = :now WHERE tenant_id = :t AND id IN (:ids)")
                    .param("c", id).param("now", Timestamp.from(now)).param("t", tenant).param("ids", named).update()
            }
            link(id, payments, derivedParties(tenant, payments, named))
            entry(id, "created", now, actor.sub, text = c.note)
            event(tenant, id, "OPEN", now)
            StoredResponse(201, mapper.writeValueAsString(view(tenant, id, entries = true)))
        }

    fun get(tenant: String, id: String): Map<String, Any?> = view(tenant, id, entries = true)

    fun list(tenant: String, statuses: List<String>, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..200) throw invalid("limit")
        var sql = "SELECT id FROM fraud_cases WHERE tenant_id = :t AND status IN (:s)"
        val params = mutableMapOf<String, Any>("t" to tenant, "s" to statuses.ifEmpty { STATUSES.toList() })
        cursor?.let {
            val (at, after) = decodeCursor(it)
            sql += " AND (updated_at, id) < (:at, :after)"
            params["at"] = Timestamp.from(at)
            params["after"] = after
        }
        sql += " ORDER BY updated_at DESC, id DESC LIMIT :n"
        params["n"] = limit + 1
        val ids = jdbc.sql(sql).params(params).query(String::class.java).list()
        val page = ids.take(limit).map { view(tenant, it, entries = false) }
        val next = if (ids.size >
            limit
        ) {
            page.last().let { encodeCursor(Instant.parse(it["updated_at"] as String), it["id"] as String) }
        } else {
            null
        }
        return mapOf("items" to page, "next_cursor" to next)
    }

    /**
     * INVESTIGATING (or a reopen, FRM only), CONFIRMED_FRAUD (a fraud reason and a checker who is
     * FRM or CMP and not the maker) or CLOSED (a closing reason). A note alone is a timeline note.
     */
    fun update(
        tenant: String,
        id: String,
        u: CaseUpdate,
        actor: Signed,
        checker: Signed?,
        key: String,
        fingerprint: String,
    ): StoredResponse = idempotency.execute("fraud-case", key, tenant, fingerprint) {
        if (u.status != null && u.status !in setOf("INVESTIGATING", "CONFIRMED_FRAUD", "CLOSED")) throw invalid("status")
        if ((u.note?.length ?: 0) > 1000) throw invalid("note")
        if (u.status == null && u.note == null) throw invalid("body")
        val current = lock(tenant, id)
        val closed = current in CLOSED_STATUSES
        val now = now()
        when (u.status) {
            null -> {
                if (closed) throw caseClosed()
                entry(id, "note", now, actor.sub, text = u.note)
            }
            "INVESTIGATING" -> {
                if (closed && actor.base != "FRM") {
                    throw ApiProblem(HttpStatus.FORBIDDEN, "REOPEN_NEEDS_FRAUD_MANAGER", "only a fraud manager reopens a case")
                }
                jdbc.sql(
                    """
                        UPDATE fraud_cases SET status = 'INVESTIGATING', closure_reason = NULL, approver = NULL, closed_at = NULL,
                          updated_at = :now WHERE id = :id
                    """.trimIndent(),
                ).param("now", Timestamp.from(now)).param("id", id).update()
                entry(id, "status", now, actor.sub, text = u.note, status = "INVESTIGATING")
            }
            else -> {
                if (closed) throw caseClosed()
                val fraud = u.status == "CONFIRMED_FRAUD"
                val reasons = if (fraud) FRAUD_REASONS else CLOSING_REASONS
                if (u.closureReason !in reasons) {
                    throw ApiProblem(HttpStatus.BAD_REQUEST, "CLOSURE_REASON_REQUIRED", "closing takes one of the closure reasons")
                }
                val approver = if (fraud) {
                    val c = checker ?: throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "closing as fraud needs FRM or CMP")
                    if (c.base !in
                        setOf("FRM", "CMP")
                    ) {
                        throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "the checker is FRM or CMP")
                    }
                    if (c.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_IS_MAKER", "the checker is someone else")
                    c.sub
                } else {
                    null
                }
                jdbc.sql(
                    """
                        UPDATE fraud_cases SET status = :s, closure_reason = :r, approver = :a, closed_at = :now, updated_at = :now
                        WHERE id = :id
                    """.trimIndent(),
                ).param("s", u.status).param("r", u.closureReason).param("a", approver).param("now", Timestamp.from(now))
                    .param("id", id).update()
                entry(id, "status", now, actor.sub, text = u.note, status = u.status)
                when {
                    fraud -> alerts.closeForCase(tenant, id, "CLOSED_FRAUD", now)
                    u.closureReason == "GENUINE" -> alerts.closeForCase(tenant, id, "CLOSED_GENUINE", now)
                }
            }
        }
        touch(id, now)
        event(tenant, id, u.status ?: current, now)
        StoredResponse(200, mapper.writeValueAsString(view(tenant, id, entries = true)))
    }

    /** A note, a task, a task done, an evidence reference, or more payments and parties. */
    fun addEntry(tenant: String, id: String, e: CaseEntryCreate, actor: Signed, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-case", key, tenant, fingerprint) {
            if ((e.text?.length ?: 0) > 1000) throw invalid("text")
            if (lock(tenant, id) in CLOSED_STATUSES) throw caseClosed()
            val now = now()
            when (e.kind) {
                "note", "task" -> {
                    if (e.text.isNullOrBlank()) throw invalid("text")
                    entry(id, e.kind, now, actor.sub, text = e.text)
                }
                "task_done" -> {
                    val task = e.taskId?.takeIf { TASK_ID.matches(it) } ?: throw invalid("task_id")
                    val tasks = jdbc.sql(
                        "SELECT kind, task_id, id FROM fraud_case_entries WHERE case_id = :c AND (id = :task OR task_id = :task)",
                    )
                        .param("c", id).param("task", task).query { rs, _ -> rs.getString(1) }.list()
                    if ("task" !in tasks) throw ApiProblem(HttpStatus.NOT_FOUND, "TASK_NOT_FOUND", "no such task in the case")
                    if ("task_done" in tasks) throw ApiProblem(HttpStatus.CONFLICT, "TASK_DONE", "the task is done")
                    entry(id, "task_done", now, actor.sub, text = e.text, taskId = task)
                }
                "evidence" -> {
                    val ev = e.evidence ?: throw invalid("evidence")
                    if (ev.name.isBlank() ||
                        ev.name.length > 120 ||
                        ev.reference.isBlank() ||
                        ev.reference.length > 200
                    ) {
                        throw invalid("evidence")
                    }
                    if (!SHA256.matches(ev.sha256)) throw invalid("evidence.sha256")
                    entry(id, "evidence", now, actor.sub, text = e.text, evidence = ev)
                }
                "link" -> {
                    val parties = e.parties ?: Parties()
                    if (e.paymentIds.isEmpty() && parties.isEmpty()) throw invalid("payment_ids")
                    if (e.paymentIds.size > MAX_PAYMENTS ||
                        e.paymentIds.any { !RiskController.PAYMENT.matches(it) }
                    ) {
                        throw invalid("payment_ids")
                    }
                    if (parties.rows().size > MAX_PAYMENTS || parties.rows().any { !PARTY.matches(it.second) }) throw invalid("parties")
                    link(id, e.paymentIds.distinct(), parties)
                    val linked = mapOf("payment_ids" to e.paymentIds.distinct(), "parties" to parties.view())
                    entry(id, "link", now, actor.sub, text = e.text, linked = mapper.writeValueAsString(linked))
                }
                else -> throw invalid("kind")
            }
            touch(id, now)
            StoredResponse(201, mapper.writeValueAsString(view(tenant, id, entries = true)))
        }

    /** FD-10: marks the case referred and answers the suspicious activity report draft. */
    fun refer(tenant: String, id: String, note: String?, actor: Signed, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-case", key, tenant, fingerprint) {
            if ((note?.length ?: 0) > 1000) throw invalid("note")
            val status = lock(tenant, id)
            val now = now()
            jdbc.sql("UPDATE fraud_cases SET referred_at = COALESCE(referred_at, :now), updated_at = :now WHERE id = :id")
                .param("now", Timestamp.from(now)).param("id", id).update()
            entry(id, "referral", now, actor.sub, text = note)
            event(tenant, id, status, now)
            val case = view(tenant, id, entries = true)

            @Suppress("UNCHECKED_CAST")
            val ids = case["payment_ids"] as List<String>
            val payments = jdbc.sql(
                """
                SELECT DISTINCT ON (payment_id) payment_id, assessed_at, amount, currency, merchant_id, score, band
                FROM risk_assessments WHERE tenant_id = :t AND payment_id IN (:ids) ORDER BY payment_id, assessed_at DESC
                """.trimIndent(),
            ).param("t", tenant).param("ids", ids).query { rs, _ -> rs.getString("payment_id") to rs.draftPayment() }.list().toMap()
            val rows = ids.map { payments[it] ?: mapOf("payment_id" to it) }
            val totals = rows.filter { it["amount"] != null }.groupBy { it["currency"] as String }.toSortedMap().map { (currency, ps) ->
                mapOf("currency" to currency, "amount" to ps.sumOf { BigDecimal(it["amount"] as String) }.setScale(2).toPlainString())
            }
            val draft = linkedMapOf(
                "case_id" to id,
                "created_at" to now.toString(),
                "case_status" to status,
                "payments" to rows,
                "totals" to totals,
                "parties" to case["parties"],
                "timeline" to case["entries"],
            )
            StoredResponse(201, mapper.writeValueAsString(draft))
        }

    private fun ResultSet.draftPayment(): Map<String, Any?> = mapOf(
        "payment_id" to getString("payment_id"),
        "at" to getTimestamp("assessed_at").toInstant().toString(),
        "amount" to getBigDecimal("amount")?.setScale(2)?.toPlainString(),
        "currency" to getString("currency"),
        "merchant_id" to getString("merchant_id"),
        "score" to getInt("score"),
        "band" to getString("band"),
    ).filterValues { it != null }

    /** The parties on the case's alerts and on the alerts and assessments of its payments. */
    private fun derivedParties(tenant: String, payments: List<String>, alertIds: List<String>): Parties {
        val rows = jdbc.sql(
            """
            SELECT fpid, device_id, merchant_id FROM fraud_alerts
            WHERE tenant_id = :t AND (payment_id IN (:p) OR id IN (:a))
            UNION SELECT NULL, NULL, merchant_id FROM risk_assessments WHERE tenant_id = :t AND payment_id IN (:p)
            """.trimIndent(),
        ).param("t", tenant).param("p", payments).param("a", alertIds.ifEmpty { listOf("") })
            .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) }.list()
        return Parties(
            rows.mapNotNull { it.first }.distinct().sorted(),
            rows.mapNotNull { it.second }.distinct().sorted(),
            rows.mapNotNull { it.third }.distinct().sorted(),
        )
    }

    private fun link(id: String, payments: List<String>, parties: Parties) {
        for (p in payments) {
            jdbc.sql("INSERT INTO fraud_case_payments (case_id, payment_id) VALUES (:c, :p) ON CONFLICT DO NOTHING")
                .param("c", id).param("p", p).update()
        }
        for ((kind, value) in parties.rows()) {
            jdbc.sql("INSERT INTO fraud_case_parties (case_id, kind, value) VALUES (:c, :k, :v) ON CONFLICT DO NOTHING")
                .param("c", id).param("k", kind).param("v", value).update()
        }
        val n = jdbc.sql("SELECT count(*) FROM fraud_case_payments WHERE case_id = :c").param("c", id).query(Long::class.java).single()
        if (n > MAX_PAYMENTS) throw ApiProblem(HttpStatus.CONFLICT, "CASE_TOO_LARGE", "a case holds at most $MAX_PAYMENTS payments")
    }

    private fun entry(
        caseId: String,
        kind: String,
        at: Instant,
        actor: String,
        text: String? = null,
        taskId: String? = null,
        status: String? = null,
        evidence: Evidence? = null,
        linked: String? = null,
    ): String {
        val id = Ids.new("fce", at)
        jdbc.sql(
            """
            INSERT INTO fraud_case_entries (id, case_id, kind, at, actor, text, task_id, status, evidence_name, evidence_reference,
              evidence_sha256, linked)
            VALUES (:id, :c, :k, :at, :actor, :text, :task, :s, :en, :er, :es, :linked)
            """.trimIndent(),
        ).param("id", id).param("c", caseId).param("k", kind).param("at", Timestamp.from(at)).param("actor", actor)
            .param("text", text).param("task", taskId).param("s", status).param("en", evidence?.name)
            .param("er", evidence?.reference).param("es", evidence?.sha256).param("linked", linked).update()
        return id
    }

    private fun lock(tenant: String, id: String): String {
        if (!ID.matches(id)) throw notFound()
        return jdbc.sql("SELECT status FROM fraud_cases WHERE id = :id AND tenant_id = :t FOR UPDATE")
            .param("id", id).param("t", tenant).query(String::class.java).optional().orElseThrow { notFound() }
    }

    private fun touch(id: String, now: Instant) {
        jdbc.sql("UPDATE fraud_cases SET updated_at = :now WHERE id = :id").param("now", Timestamp.from(now)).param("id", id).update()
    }

    private fun view(tenant: String, id: String, entries: Boolean): Map<String, Any?> {
        if (!ID.matches(id)) throw notFound()
        val case = jdbc.sql("SELECT * FROM fraud_cases WHERE id = :id AND tenant_id = :t").param("id", id).param("t", tenant)
            .query { rs, _ ->
                fun time(c: String) = rs.getTimestamp(c)?.toInstant()?.toString()
                linkedMapOf<String, Any?>(
                    "id" to rs.getString("id"),
                    "status" to rs.getString("status"),
                    "title" to rs.getString("title"),
                    "closure_reason" to rs.getString("closure_reason"),
                    "approver" to rs.getString("approver"),
                    "created_by" to rs.getString("created_by"),
                    "created_at" to time("created_at"),
                    "updated_at" to time("updated_at"),
                    "closed_at" to time("closed_at"),
                    "referred_at" to time("referred_at"),
                )
            }.optional().orElseThrow { notFound() }
        case["payment_ids"] = jdbc.sql("SELECT payment_id FROM fraud_case_payments WHERE case_id = :c ORDER BY payment_id")
            .param("c", id).query(String::class.java).list()
        case["alert_ids"] = jdbc.sql("SELECT id FROM fraud_alerts WHERE tenant_id = :t AND case_id = :c ORDER BY created_at, id")
            .param("t", tenant).param("c", id).query(String::class.java).list()
        val parties = jdbc.sql("SELECT kind, value FROM fraud_case_parties WHERE case_id = :c ORDER BY kind, value")
            .param("c", id).query { rs, _ -> rs.getString(1) to rs.getString(2) }.list()
        fun of(kind: String) = parties.filter { it.first == kind }.map { it.second }
        case["parties"] = Parties(of("fpid"), of("device"), of("merchant")).view()
        val timeline = jdbc.sql("SELECT * FROM fraud_case_entries WHERE case_id = :c ORDER BY at, id")
            .param("c", id).query { rs, _ -> rs.entry() }.list()
        val done = timeline.filter { it["kind"] == "task_done" }.map { it["task_id"] }.toSet()
        case["open_tasks"] = timeline.count { it["kind"] == "task" && it["id"] !in done }
        if (entries) case["entries"] = timeline.map { if (it["kind"] == "task") it + ("done" to (it["id"] in done)) else it }
        return case.filterValues { it != null }
    }

    private fun ResultSet.entry(): Map<String, Any?> {
        val linked: Map<String, Any?> = getString("linked")?.let { mapper.readValue(it) } ?: emptyMap()
        val evidence = getString("evidence_reference")?.let {
            mapOf("name" to getString("evidence_name"), "reference" to it, "sha256" to getString("evidence_sha256"))
        }
        return linkedMapOf(
            "id" to getString("id"),
            "kind" to getString("kind"),
            "at" to getTimestamp("at").toInstant().toString(),
            "actor" to getString("actor"),
            "text" to getString("text"),
            "task_id" to getString("task_id"),
            "status" to getString("status"),
            "evidence" to evidence,
            "payment_ids" to linked["payment_ids"],
            "parties" to linked["parties"],
        ).filterValues { it != null }
    }

    /** `fraud.case.updated` carries the case's status only: never a note, a party or an amount. */
    private fun event(tenant: String, caseId: String, status: String, at: Instant) = outbox.write(
        OutboxEvent(
            "facepal.fraud.v1",
            tenant,
            caseId,
            "FRAUD_CASE_UPDATED",
            mapper.writeValueAsString(
                mapOf(
                    "id" to Ids.new("evt"),
                    "occurred_at" to at.toEpochMilli(),
                    "tenant_id" to tenant,
                    "traceparent" to TraceHolder.get(),
                    "type" to "FRAUD_CASE_UPDATED",
                    "case_id" to caseId,
                    "fraud_status" to status,
                ),
            ),
            TraceHolder.get(),
        ),
    )

    private fun now() = clock.instant().truncatedTo(ChronoUnit.MILLIS)

    private fun encodeCursor(at: Instant, id: String) =
        Base64.getUrlEncoder().withoutPadding().encodeToString("${at.toEpochMilli()}|$id".toByteArray())

    private fun decodeCursor(c: String): Pair<Instant, String> = runCatching {
        val (ms, id) = String(Base64.getUrlDecoder().decode(c)).split('|', limit = 2)
        require(ID.matches(id))
        Instant.ofEpochMilli(ms.toLong()) to id
    }.getOrElse { throw invalid("cursor") }

    private fun caseClosed() = ApiProblem(HttpStatus.CONFLICT, "CASE_CLOSED", "the case is closed; a fraud manager may reopen it")

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "CASE_NOT_FOUND", "no such case")

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val MAX_PAYMENTS = 500
        val STATUSES = setOf("OPEN", "INVESTIGATING", "CONFIRMED_FRAUD", "CLOSED")
        val CLOSED_STATUSES = setOf("CONFIRMED_FRAUD", "CLOSED")
        val CLOSING_REASONS = setOf("GENUINE", "INSUFFICIENT_EVIDENCE", "DUPLICATE", "OTHER")
        val FRAUD_REASONS = FaceChecks.FRAUD_TYPES + setOf("ACCOUNT_TAKEOVER", "SOCIAL_ENGINEERING", "OTHER")
        val ID = Alerts.CASE_ID
        val TASK_ID = Regex("^fce_[0-9A-HJKMNP-TV-Z]{26}$")
        val SHA256 = Regex("^[0-9a-f]{64}$")
        val PARTY = Regex("^[A-Za-z0-9._:-]{1,80}$")
    }
}
