package example.facepal.merchantapi.dashboard

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.payments.MerchantPayments
import example.facepal.merchantapi.registry.Registry
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** The dashboard user gateway-api verified (X-FacePal-Actor-Sub/-Base), or the checker. */
data class Staff(val sub: String, val base: String?)

/** listMerchantPayments filters (ME-02). */
data class PaymentFilter(val status: String?, val from: Instant?, val to: Instant?, val limit: Int, val cursor: String?)

/**
 * The bank dashboard's Merchants module (gateway-v1 `listMerchants`, `getMerchant`,
 * `listMerchantPayments`, `suspendMerchant`, `reinstateMerchant`; ME-01 to ME-03, ADR-0044), for
 * the merchants of the bank in X-FacePal-Tenant only. No IBAN, webhook URL, secret or credential
 * leaves here: the account is its last four characters.
 */
class MerchantDirectory(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val idempotency: IdempotentResponses,
    private val registry: Registry,
    private val payments: MerchantPayments,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(MerchantDirectory::class.java)

    /** ME-01: the bank's merchants by name; the month's figures come from listMerchantActivity. */
    fun list(tenantId: String, status: String?, q: String?, limit: Int, cursor: String?): Map<String, Any?> {
        if (status != null && status !in STATUSES) throw invalid("status")
        if (q != null && q.length !in 2..80) throw invalid("q")
        if (limit !in 1..500) throw invalid("limit")
        val after = cursor?.let { decode(it, 2) }
        val rows =
            jdbc
                .sql(
                    """
                    SELECT m.*, (SELECT count(*) FROM terminals t WHERE t.merchant_id = m.id) AS terminal_count
                    FROM merchants m
                    WHERE m.tenant_id = :tenant
                      AND (CAST(:status AS VARCHAR) IS NULL OR m.status = :status)
                      AND (CAST(:q AS VARCHAR) IS NULL OR position(lower(:q) in lower(m.name)) > 0 OR position(lower(:q) in m.id) > 0)
                      AND (CAST(:afterName AS VARCHAR) IS NULL OR (m.name, m.id) > (:afterName, :afterId))
                    ORDER BY m.name, m.id
                    LIMIT :limit
                    """.trimIndent(),
                ).param("tenant", tenantId)
                .param("status", status)
                .param("q", q)
                .param("afterName", after?.get(0))
                .param("afterId", after?.get(1))
                .param("limit", limit + 1)
                .query { rs, _ -> Triple(rs.getString("name"), rs.getString("id"), summary(rs)) }
                .list()
        val page = rows.take(limit)
        val next = if (rows.size > limit) encode(page.last().first, page.last().second) else null
        return mapOf("items" to page.map { it.third }, "next_cursor" to next)
    }

    /** ME-02: one merchant, with the last 30 days' payment counts, recent refunds and suspensions. */
    fun get(tenantId: String, id: String): Map<String, Any?> {
        val m = summaryOf(tenantId, id)
        val since = clock.instant().minus(Duration.ofDays(30))
        val counts =
            jdbc
                .sql("SELECT status, count(*) FROM merchant_requests WHERE merchant_id = :m AND created_at >= :since GROUP BY status")
                .param("m", id)
                .param("since", Timestamp.from(since))
                .query { rs, _ -> rs.getString(1) to rs.getInt(2) }
                .list()
                .toMap(sortedMapOf())
        val refunds =
            jdbc
                .sql("SELECT * FROM merchant_refunds WHERE merchant_id = :m ORDER BY created_at DESC, refund_id DESC LIMIT 20")
                .param("m", id)
                .query { rs, _ ->
                    linkedMapOf(
                        "refund_id" to rs.getString("refund_id"),
                        "payment_id" to rs.getString("payment_id"),
                        "amount" to rs.getString("amount"),
                        "currency" to rs.getString("currency"),
                        "status" to rs.getString("status"),
                        "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
                    ).filterValues { it != null }
                }.list()
        val suspensions = suspensions(id)
        return m + mapOf(
            "suspension" to suspensions.firstOrNull { it["lifted_at"] == null },
            "suspensions" to suspensions,
            "payment_counts" to counts,
            "recent_refunds" to refunds,
        ).filterValues { it != null }
    }

    /** ME-02: the merchant's payment requests, newest first; the counts on [get] link here. */
    fun payments(tenantId: String, id: String, f: PaymentFilter): Map<String, Any?> {
        summaryOf(tenantId, id)
        if (f.status != null && f.status !in PAYMENT_STATUSES) throw invalid("status")
        if (f.limit !in 1..500) throw invalid("limit")
        val after = f.cursor?.let { decode(it, 2) }
        val afterAt = after?.let { runCatching { Timestamp.from(Instant.parse(it[0])) }.getOrNull() ?: throw invalid("cursor") }
        val rows =
            jdbc
                .sql(
                    """
                    SELECT * FROM merchant_requests
                    WHERE merchant_id = :m
                      AND (CAST(:status AS VARCHAR) IS NULL OR status = :status)
                      AND (CAST(:from AS TIMESTAMPTZ) IS NULL OR created_at >= :from)
                      AND (CAST(:to AS TIMESTAMPTZ) IS NULL OR created_at < :to)
                      AND (CAST(:afterAt AS TIMESTAMPTZ) IS NULL OR (created_at, request_id) < (:afterAt, :afterId))
                    ORDER BY created_at DESC, request_id DESC
                    LIMIT :limit
                    """.trimIndent(),
                ).param("m", id)
                .param("status", f.status)
                .param("from", f.from?.let(Timestamp::from))
                .param("to", f.to?.let(Timestamp::from))
                .param("afterAt", afterAt)
                .param("afterId", after?.get(1))
                .param("limit", f.limit + 1)
                .query { rs, _ -> payment(rs) }
                .list()
        val page = rows.take(f.limit)
        val next = if (rows.size > f.limit) page.last().let { encode(it["created_at"] as String, it["request_id"] as String) } else null
        return mapOf("items" to page, "next_cursor" to next)
    }

    /**
     * ME-03: suspends the merchant once a checker who is not the maker approved (gateway-api
     * verified both). From the commit the merchant's credentials are refused (MERCHANT_SUSPENDED);
     * its waiting requests are cancelled right after, and by the worker's sweep if that fails.
     */
    fun suspend(
        tenantId: String,
        id: String,
        reason: String,
        actor: Staff,
        checker: Staff?,
        key: String,
        fingerprint: String,
    ): StoredResponse {
        checkPair(actor, checker)
        if (reason.isBlank() || reason.length > 500) throw invalid("reason")
        val answer =
            idempotency.execute("merchant-suspend:$id", key, tenantId, fingerprint) {
                val status = lock(tenantId, id)
                if (status != "ACTIVE") throw ApiProblem(HttpStatus.CONFLICT, "ALREADY_SUSPENDED", "the merchant is not active")
                val now = clock.instant()
                val sid = Ids.new("sus", now)
                jdbc
                    .sql(
                        """
                        INSERT INTO merchant_suspensions (id, merchant_id, tenant_id, reason, created_at, created_by, approved_by)
                        VALUES (:id, :m, :tenant, :reason, :now, :by, :checker)
                        """.trimIndent(),
                    ).param("id", sid)
                    .param("m", id)
                    .param("tenant", tenantId)
                    .param("reason", reason)
                    .param("now", Timestamp.from(now))
                    .param("by", actor.sub)
                    .param("checker", checker!!.sub)
                    .update()
                setStatus(id, "SUSPENDED", now)
                log.info("merchant suspended tenant={} merchant_id={} suspension={}", tenantId, id, sid)
                StoredResponse(201, mapper.writeValueAsString(suspensions(id).first { it["id"] == sid }))
            }
        if (answer.status == 201) {
            val sid = mapper.readTree(answer.body).path("id").asText()
            registry.merchant(id)?.let { payments.cancelWaiting(it, sid) }
        }
        return answer
    }

    /** ME-03: lifts the suspension with a checker who is not the maker. A repeat answers the same. */
    fun reinstate(tenantId: String, id: String, suspensionId: String, actor: Staff, checker: Staff?) {
        checkPair(actor, checker)
        tx.executeWithoutResult {
            val status = lock(tenantId, id)
            val lifted =
                jdbc
                    .sql("SELECT lifted_at FROM merchant_suspensions WHERE id = :id AND merchant_id = :m FOR UPDATE")
                    .param("id", suspensionId)
                    .param("m", id)
                    .query { rs, _ -> listOf(rs.getTimestamp(1)) }
                    .optional()
                    .orElse(null) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "SUSPENSION_NOT_FOUND", "no such suspension for this merchant")
            if (lifted[0] != null) return@executeWithoutResult
            val now = clock.instant()
            jdbc
                .sql("UPDATE merchant_suspensions SET lifted_at = :now, lifted_by = :by, lift_approved_by = :checker WHERE id = :id")
                .param("now", Timestamp.from(now))
                .param("by", actor.sub)
                .param("checker", checker!!.sub)
                .param("id", suspensionId)
                .update()
            if (status == "SUSPENDED") setStatus(id, "ACTIVE", now)
            log.info("merchant reinstated tenant={} merchant_id={} suspension={}", tenantId, id, suspensionId)
        }
    }

    private fun checkPair(actor: Staff, checker: Staff?) {
        if (checker == null) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "this needs a checker")
        if (checker.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "MAKER_CANNOT_APPROVE", "the checker must be someone else")
    }

    /** Locks the bank's merchant row and returns its status; 404 for another bank's merchant. */
    private fun lock(tenantId: String, id: String): String = jdbc
        .sql("SELECT status FROM merchants WHERE id = :id AND tenant_id = :tenant FOR UPDATE")
        .param("id", id)
        .param("tenant", tenantId)
        .query(String::class.java)
        .optional()
        .orElseThrow { notFound() }

    private fun setStatus(id: String, status: String, now: Instant) {
        jdbc
            .sql("UPDATE merchants SET status = :s, updated_at = :now WHERE id = :id")
            .param("s", status)
            .param("now", Timestamp.from(now))
            .param("id", id)
            .update()
    }

    private fun summaryOf(tenantId: String, id: String): Map<String, Any?> = jdbc
        .sql(
            """
            SELECT m.*, (SELECT count(*) FROM terminals t WHERE t.merchant_id = m.id) AS terminal_count
            FROM merchants m WHERE m.id = :id AND m.tenant_id = :tenant
            """.trimIndent(),
        ).param("id", id)
        .param("tenant", tenantId)
        .query { rs, _ -> summary(rs) }
        .optional()
        .orElseThrow { notFound() }

    private fun suspensions(id: String): List<Map<String, Any?>> = jdbc
        .sql("SELECT * FROM merchant_suspensions WHERE merchant_id = :m ORDER BY created_at DESC, id DESC LIMIT 20")
        .param("m", id)
        .query { rs, _ ->
            linkedMapOf(
                "id" to rs.getString("id"),
                "merchant_id" to rs.getString("merchant_id"),
                "reason" to rs.getString("reason"),
                "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
                "created_by" to rs.getString("created_by"),
                "approved_by" to rs.getString("approved_by"),
                "lifted_at" to rs.getTimestamp("lifted_at")?.toInstant()?.toString(),
                "lifted_by" to rs.getString("lifted_by"),
            ).filterValues { it != null }
        }.list()

    private fun summary(rs: ResultSet): Map<String, Any?> = linkedMapOf(
        "id" to rs.getString("id"),
        "name" to rs.getString("name"),
        "masked_account" to rs.getString("account_last4")?.let { "…$it" },
        "category_code" to rs.getString("category_code"),
        "fee_plan" to rs.getString("fee_plan"),
        "status" to rs.getString("status"),
        "onboarded_at" to rs.getTimestamp("onboarded_at")?.toInstant()?.toString(),
        "terminals" to rs.getInt("terminal_count"),
    ).filterValues { it != null }

    private fun payment(rs: ResultSet): Map<String, Any?> = linkedMapOf(
        "request_id" to rs.getString("request_id"),
        "payment_id" to rs.getString("payment_id"),
        "terminal_id" to rs.getString("terminal_id"),
        "amount" to rs.getString("amount"),
        "currency" to rs.getString("currency"),
        "status" to rs.getString("status"),
        "reason_code" to rs.getString("reason_code"),
        "end_to_end_id" to rs.getString("end_to_end_id"),
        "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
        "updated_at" to rs.getTimestamp("updated_at").toInstant().toString(),
    ).filterValues { it != null }

    private fun encode(vararg parts: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(parts.joinToString("\n").toByteArray())

    private fun decode(cursor: String, size: Int): List<String> {
        val parts = runCatching { String(Base64.getUrlDecoder().decode(cursor)).split("\n") }.getOrNull()
        if (parts == null || parts.size != size) throw invalid("cursor")
        return parts
    }

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "MERCHANT_NOT_FOUND", "no such merchant in this bank")

    companion object {
        val STATUSES = setOf("ACTIVE", "SUSPENDED", "CLOSED")

        /** gateway-v1 MerchantPaymentStatus. */
        val PAYMENT_STATUSES =
            setOf(
                "CREATED", "AUTHORISED", "HELD", "SUBMITTED", "SENT", "UNKNOWN", "CREDITED", "FINAL", "DECLINED", "REJECTED", "EXPIRED",
                "CANCELLED", "REFUNDED",
            )

        fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")
    }
}
