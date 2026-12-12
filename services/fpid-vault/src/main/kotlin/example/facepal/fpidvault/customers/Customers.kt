package example.facepal.fpidvault.customers

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.common.Money
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.enrolment.Validation
import example.facepal.fpidvault.tenants.TenantDirectory
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

/** An iBURAQ cap for one currency (ADR-0043): decimal strings, from the vault's configuration. */
data class IburaqCap(val perPayment: String, val perDay: String)

/** The acting user gateway-api verified (X-FacePal-Actor-Sub/-Base) and, where needed, the checker. */
data class Actor(val sub: String, val base: String?)

data class BlockIn(val scope: String, val deviceId: String?, val reasonCode: String?, val reason: String, val expiresAt: String?)

data class LimitsChange(val perPayment: String, val perDay: String, val currency: String)

/**
 * The dashboard's Customers module (gateway-v1 `getCustomer`, `blockCustomer`, `unblockCustomer`,
 * `changeCustomerLimits`, `forceReEnrolment`; CU-01 to CU-06, ADR-0043). A bank sees only its own
 * customers. Answers carry IDs, statuses, dates and limits: never a customer or account
 * reference, a card number or anything about a face. Logs carry IDs and codes only.
 */
class Customers(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val idempotency: IdempotentResponses,
    private val tenants: TenantDirectory,
    private val caps: Map<String, IburaqCap>,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Customers::class.java)

    /** CU-01, CU-02, CU-03: the profile, its devices and blocks, and the ceiling for its limits. */
    fun get(tenantId: String, fpid: String): Map<String, Any?> {
        val f = fpid(tenantId, fpid, lock = false)
        val now = clock.instant()
        val blocks = blocks(fpid, now)
        val customerBlocked = blocks.any { it["active"] == true && it["scope"] == "customer" }
        val blockedDevices = blocks.filter { it["active"] == true && it["scope"] == "device" }.map { it["device_id"] }.toSet()
        val devices =
            jdbc
                .sql(
                    """
                    SELECT id, key_id, status, platform, model, os_version, sdk_version, attestation_type, attestation_sha256,
                           created_at, revoked_at
                    FROM devices WHERE fpid = :fpid ORDER BY created_at DESC, id
                    """.trimIndent(),
                ).param("fpid", fpid)
                .query { rs, _ ->
                    val id = rs.getString("id")
                    val created = rs.getTimestamp("created_at").toInstant()
                    val status =
                        when {
                            rs.getString("status") != "ACTIVE" -> rs.getString("status")
                            id in blockedDevices -> "BLOCKED"
                            f.reenrolmentAt != null && created < f.reenrolmentAt -> "REENROLMENT_REQUIRED"
                            else -> "ACTIVE"
                        }
                    mapOf(
                        "id" to id,
                        "key_id" to rs.getString("key_id"),
                        "status" to status,
                        "platform" to rs.getString("platform"),
                        "model" to rs.getString("model"),
                        "os" to rs.getString("os_version"),
                        "sdk_version" to rs.getString("sdk_version"),
                        "enrolled_at" to created.toString(),
                        "revoked_at" to rs.getTimestamp("revoked_at")?.toInstant()?.toString(),
                        // The attestation at enrolment: its type and the digest of the token, never the token.
                        "attestations" to listOf(
                            mapOf(
                                "at" to created.toString(),
                                "type" to rs.getString("attestation_type"),
                                "sha256" to rs.getString("attestation_sha256"),
                            ),
                        ),
                    ).filterValues { it != null }
                }.list()
        // Token references only (CU-01): the account's ID, type and the bank's label. The
        // reference itself stays encrypted; nothing here decrypts it.
        val methods =
            jdbc
                .sql("SELECT id, type, label, is_default FROM accounts WHERE fpid = :fpid ORDER BY is_default DESC, created_at, id")
                .param("fpid", fpid)
                .query { rs, _ ->
                    mapOf("id" to rs.getString(1), "type" to rs.getString(2), "label" to rs.getString(3), "is_default" to rs.getBoolean(4))
                        .filterValues { it != null }
                }.list()
        val consentAt =
            jdbc
                .sql("SELECT max(accepted_at) FROM consents WHERE fpid = :fpid AND withdrawn_at IS NULL")
                .param("fpid", fpid)
                .query { rs, _ -> rs.getTimestamp(1)?.toInstant() }
                .single()
        val status =
            when {
                f.status != "ACTIVE" -> f.status
                customerBlocked -> "BLOCKED"
                else -> "ACTIVE"
            }
        return mapOf(
            "fpid" to fpid,
            "status" to status,
            "enrolled_at" to f.createdAt.toString(),
            "idplus_link" to "verified", // the vault enrols only iDplus-verified customers
            "consent_at" to consentAt?.toString(),
            "limits" to mapOf("per_payment" to f.perPayment, "per_day" to f.perDay, "currency" to f.currency),
            "limit_caps" to ceiling(tenantId, f.currency),
            "devices" to devices,
            "payment_methods" to methods,
            "blocks" to blocks,
            "reenrolment_requested_at" to f.reenrolmentAt?.toString(),
        ).filterValues { it != null }
    }

    /** CU-03: a block on the customer or one of their devices; the trust engine refuses its next approval. */
    fun block(tenantId: String, fpid: String, b: BlockIn, actor: Actor, key: String, fingerprint: String): StoredResponse {
        if (b.scope !in SCOPES) throw invalid("scope")
        if ((b.scope == "device") != (b.deviceId != null)) throw invalid("device_id")
        val code = b.reasonCode ?: "OTHER"
        if (code !in REASON_CODES) throw invalid("reason_code")
        if (b.reason.isBlank() || b.reason.length > 500) throw invalid("reason")
        val expires = b.expiresAt?.let { parse(it) ?: throw invalid("expires_at") }
        return idempotency.execute("customer-block:$fpid", key, tenantId, fingerprint) {
            val f = fpid(tenantId, fpid, lock = true)
            if (f.status !=
                "ACTIVE"
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "FPID_SWITCHED_OFF", "FacePal is switched off for this customer")
            }
            val now = clock.instant()
            if (expires != null && !expires.isAfter(now)) throw invalid("expires_at")
            if (b.deviceId != null) {
                val owner =
                    jdbc
                        .sql("SELECT fpid FROM devices WHERE id = :id AND tenant_id = :tenant")
                        .param("id", b.deviceId)
                        .param("tenant", tenantId)
                        .query(String::class.java)
                        .optional()
                        .orElse(null)
                if (owner != fpid) throw ApiProblem(HttpStatus.NOT_FOUND, "DEVICE_NOT_FOUND", "no such device for this customer")
            }
            if (blocks(fpid, now).any { it["active"] == true && it["scope"] == b.scope && it["device_id"] == b.deviceId }) {
                throw ApiProblem(HttpStatus.CONFLICT, "ALREADY_BLOCKED", "an active block already covers this")
            }
            val id = Ids.new("blk", now)
            jdbc
                .sql(
                    """
                    INSERT INTO blocks (id, fpid, tenant_id, scope, device_id, reason_code, reason, created_at, created_by, expires_at)
                    VALUES (:id, :fpid, :tenant, :scope, :device, :code, :reason, :now, :by, :expires)
                    """.trimIndent(),
                ).param("id", id)
                .param("fpid", fpid)
                .param("tenant", tenantId)
                .param("scope", b.scope)
                .param("device", b.deviceId)
                .param("code", code)
                .param("reason", b.reason)
                .param("now", Timestamp.from(now))
                .param("by", actor.sub)
                .param("expires", expires?.let(Timestamp::from))
                .update()
            log.info("blocked tenant={} fpid={} block={} scope={} code={}", tenantId, fpid, id, b.scope, code)
            StoredResponse(201, mapper.writeValueAsString(blocks(fpid, now).first { it["id"] == id }))
        }
    }

    /** CU-03: lifting a block needs a checker who is not the maker (gateway-api verified both). Repeats answer the same. */
    fun unblock(tenantId: String, fpid: String, blockId: String, actor: Actor, checker: Actor?) {
        if (checker == null) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "lifting a block needs a checker")
        if (checker.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "MAKER_CANNOT_APPROVE", "the checker must be someone else")
        tx.executeWithoutResult {
            fpid(tenantId, fpid, lock = true)
            val lifted =
                jdbc
                    .sql("SELECT lifted_at FROM blocks WHERE id = :id AND fpid = :fpid FOR UPDATE")
                    .param("id", blockId)
                    .param("fpid", fpid)
                    .query { rs, _ -> listOf(rs.getTimestamp(1)) }
                    .optional()
                    .orElse(null) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "BLOCK_NOT_FOUND", "no such block for this customer")
            if (lifted[0] != null) return@executeWithoutResult
            jdbc
                .sql("UPDATE blocks SET lifted_at = :now, lifted_by = :by, lift_checker = :checker WHERE id = :id")
                .param("now", Timestamp.from(clock.instant()))
                .param("by", actor.sub)
                .param("checker", checker.sub)
                .param("id", blockId)
                .update()
            log.info("block lifted tenant={} fpid={} block={}", tenantId, fpid, blockId)
        }
    }

    /** CU-04: within the lower of the bank's product limits and the iBURAQ caps; 422 names the ceiling. */
    fun changeLimits(
        tenantId: String,
        fpid: String,
        l: LimitsChange,
        actor: Actor,
        checker: Actor?,
        key: String,
        fingerprint: String,
    ): StoredResponse {
        if (checker == null) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "changing limits needs a checker")
        if (checker.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "MAKER_CANNOT_APPROVE", "the checker must be someone else")
        if (!CURRENCY.matches(l.currency)) throw invalid("currency")
        if (!Money.isValidAmount(l.perPayment)) throw invalid("per_payment")
        if (!Money.isValidAmount(l.perDay)) throw invalid("per_day")
        val each = Money.of(l.perPayment, l.currency)
        val day = Money.of(l.perDay, l.currency)
        if (each <= Money.zero(l.currency) || each > day) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_LIMITS", "the payment limit must be above 0 and at most the daily limit")
        }
        refuseAboveCeiling(tenantId, each, day)
        return idempotency.execute("customer-limits:$fpid", key, tenantId, fingerprint) {
            val f = fpid(tenantId, fpid, lock = true)
            if (f.status !=
                "ACTIVE"
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "FPID_SWITCHED_OFF", "FacePal is switched off for this customer")
            }
            val now = Timestamp.from(clock.instant())
            jdbc
                .sql(
                    """
                    UPDATE fpids SET per_payment = :pp, per_day = :pd, limit_currency = :cur, limits_changed_at = :now,
                                     limits_changed_by = :by, limits_checked_by = :checker, updated_at = :now
                    WHERE id = :id
                    """.trimIndent(),
                ).param("pp", l.perPayment)
                .param("pd", l.perDay)
                .param("cur", l.currency)
                .param("now", now)
                .param("by", actor.sub)
                .param("checker", checker.sub)
                .param("id", fpid)
                .update()
            log.info("limits changed tenant={} fpid={}", tenantId, fpid)
            StoredResponse(200, mapper.writeValueAsString(get(tenantId, fpid)))
        }
    }

    /** CU-06: every device enrolled before now must enrol again; its next approval is refused with REENROLMENT_REQUIRED. */
    fun forceReEnrolment(tenantId: String, fpid: String, reason: String, actor: Actor, key: String, fingerprint: String): StoredResponse {
        if (reason.isBlank() || reason.length > 500) throw invalid("reason")
        return idempotency.execute("customer-reenrolment:$fpid", key, tenantId, fingerprint) {
            val f = fpid(tenantId, fpid, lock = true)
            if (f.status !=
                "ACTIVE"
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "FPID_SWITCHED_OFF", "FacePal is switched off for this customer")
            }
            val now = Timestamp.from(clock.instant())
            jdbc
                .sql("UPDATE fpids SET reenrolment_requested_at = :now, reenrolment_requested_by = :by, updated_at = :now WHERE id = :id")
                .param("now", now)
                .param("by", actor.sub)
                .param("id", fpid)
                .update()
            log.info("re-enrolment requested tenant={} fpid={}", tenantId, fpid)
            StoredResponse(200, mapper.writeValueAsString(get(tenantId, fpid)))
        }
    }

    /** The lower of the bank's product limits and the iBURAQ cap for [currency]; null when the bank has no limits for it. */
    fun ceiling(tenantId: String, currency: String): Map<String, String>? {
        val bank = tenants.find(tenantId)?.limits?.get(currency) ?: return null
        val cap = caps[currency]
        fun lower(a: String, b: String?) = if (b != null && BigDecimal(b) < BigDecimal(a)) b else a
        return mapOf(
            "per_payment" to lower(bank.maxPayment, cap?.perPayment),
            "per_day" to lower(bank.maxDaily, cap?.perDay),
            "currency" to currency,
            "iburaq_per_payment" to cap?.perPayment,
            "iburaq_per_day" to cap?.perDay,
        ).filterValues { it != null }.mapValues { it.value!! }
    }

    private fun refuseAboveCeiling(tenantId: String, each: Money, day: Money) {
        val c = each.currency
        val bank = tenants.find(tenantId)?.limits?.get(c)
            ?: throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "LIMIT_CURRENCY_NOT_SUPPORTED", "the bank has no FacePal limits in $c")
        caps[c]?.let { cap ->
            if (each > Money.of(cap.perPayment, c) || day > Money.of(cap.perDay, c)) {
                throw ApiProblem(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "LIMIT_ABOVE_IBURAQ_CAP",
                    "iBURAQ caps FacePal payments at ${cap.perPayment} $c per payment and ${cap.perDay} $c per day",
                )
            }
        }
        if (each > Money.of(bank.maxPayment, c) || day > Money.of(bank.maxDaily, c)) {
            throw ApiProblem(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "LIMIT_ABOVE_BANK_LIMIT",
                "the bank's FacePal limits are ${bank.maxPayment} $c per payment and ${bank.maxDaily} $c per day",
            )
        }
    }

    private data class FpidRow(
        val status: String,
        val perPayment: String,
        val perDay: String,
        val currency: String,
        val createdAt: Instant,
        val reenrolmentAt: Instant?,
    )

    private fun fpid(tenantId: String, fpid: String, lock: Boolean): FpidRow {
        if (!Validation.FPID.matches(fpid)) throw notFound()
        return jdbc
            .sql(
                "SELECT status, per_payment, per_day, limit_currency, created_at, reenrolment_requested_at FROM fpids " +
                    "WHERE id = :id AND tenant_id = :tenant" + if (lock) " FOR UPDATE" else "",
            ).param("id", fpid)
            .param("tenant", tenantId)
            .query { rs, _ ->
                FpidRow(
                    rs.getString(1),
                    rs.getString(2),
                    rs.getString(3),
                    rs.getString(4),
                    rs.getTimestamp(5).toInstant(),
                    rs.getTimestamp(6)?.toInstant(),
                )
            }.optional()
            .orElse(null) ?: throw notFound()
    }

    /** Newest first; `active` while not lifted and not expired at [now]. */
    private fun blocks(fpid: String, now: Instant): List<Map<String, Any?>> = jdbc
        .sql(
            """
            SELECT id, scope, device_id, reason_code, reason, created_at, created_by, expires_at, lifted_at, lifted_by
            FROM blocks WHERE fpid = :fpid ORDER BY created_at DESC, id DESC
            """.trimIndent(),
        ).param("fpid", fpid)
        .query { rs, _ -> blockView(rs, now) }
        .list()

    private fun blockView(rs: ResultSet, now: Instant): Map<String, Any?> {
        val expires = rs.getTimestamp("expires_at")?.toInstant()
        val lifted = rs.getTimestamp("lifted_at")?.toInstant()
        return mapOf(
            "id" to rs.getString("id"),
            "scope" to rs.getString("scope"),
            "device_id" to rs.getString("device_id"),
            "reason_code" to rs.getString("reason_code"),
            "reason" to rs.getString("reason"),
            "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
            "created_by" to rs.getString("created_by"),
            "expires_at" to expires?.toString(),
            "lifted_at" to lifted?.toString(),
            "lifted_by" to rs.getString("lifted_by"),
            "active" to (lifted == null && (expires == null || expires.isAfter(now))),
        ).filterValues { it != null }
    }

    private fun parse(s: String): Instant? = runCatching { Instant.parse(s) }.getOrNull()

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "FPID_NOT_FOUND", "no such FPID for this bank")

    companion object {
        val SCOPES = setOf("customer", "device")
        val REASON_CODES = setOf("FRAUD_SUSPECTED", "CUSTOMER_REQUEST", "DEVICE_LOST", "DEVICE_COMPROMISED", "COMPLIANCE", "OTHER")
        private val CURRENCY = Regex("^[A-Z]{3}$")
    }
}
