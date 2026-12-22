package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.riskengine.policy.PolicyError
import example.facepal.riskengine.policy.RiskPolicy
import example.facepal.riskengine.policy.RulePolicies
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.Base64

/** One setting the bank may tune, named by its path in the tenant file's `risk` block. */
data class RuleDef(
    val id: String,
    val description: String,
    val unit: String,
    val level: String,
    val stricter: String,
    val currency: String? = null,
    val read: (RiskPolicy) -> String,
)

data class ProposalCreate(
    val ruleId: String,
    val proposedValue: String? = null,
    /** Deprecated: a number; for an amount, in minor units. */
    val proposedThreshold: BigDecimal? = null,
    val currency: String? = null,
    val justification: String? = null,
    val evidence: String? = null,
)

/**
 * The bank's rules and their changes (FD-08, ADR-0041). A proposal reaches the engine only once
 * a fraud manager approved it (the checker). Bank-level settings apply at once, model-level
 * ones (the band edges) wait for FacePal as AWAITING_FACEPAL until [decide]; either way a value looser than
 * FacePal allows is refused with the tenant file's own checks.
 */
class Rules(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val policies: RulePolicies,
) {
    private val log = LoggerFactory.getLogger(Rules::class.java)

    fun list(tenant: String, limit: Int, cursor: String?): Map<String, Any?> {
        if (limit !in 1..200) throw invalid("limit")
        val policy = policies.of(tenant) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "no such bank")
        val start = cursor?.let {
            runCatching { String(Base64.getUrlDecoder().decode(it)).toInt() }.getOrNull()?.takeIf { n -> n in CATALOG.indices }
                ?: throw invalid("cursor")
        } ?: 0
        val page = CATALOG.drop(start).take(limit)
        val next = (start + limit).takeIf {
            it < CATALOG.size
        }?.let { Base64.getUrlEncoder().withoutPadding().encodeToString("$it".toByteArray()) }
        return mapOf("items" to page.map { view(it, policy) }, "next_cursor" to next)
    }

    fun propose(tenant: String, p: ProposalCreate, actor: Signed, checker: Signed?, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-rule", key, tenant, fingerprint) {
            val rule = BY_ID[p.ruleId] ?: throw ApiProblem(HttpStatus.NOT_FOUND, "RULE_NOT_FOUND", "no such rule")
            val c = checker ?: throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "a fraud manager approves a rule change")
            if (c.base != "FRM") throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "a fraud manager approves a rule change")
            if (c.sub == actor.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_IS_MAKER", "the checker is someone else")
            if ((p.justification?.length ?: 0) > 1000 || (p.evidence?.length ?: 0) > 1000) throw invalid("justification")
            if (p.currency != rule.currency && !(p.currency == null && rule.currency != null)) throw invalid("currency")
            val value = normalise(rule, p)
            val overrides = policies.overrides(tenant) + (rule.id to value)
            try {
                policies.effective(tenant, overrides)
            } catch (e: PolicyError) {
                throw ApiProblem(
                    HttpStatus.UNPROCESSABLE_ENTITY,
                    "RULE_OUTSIDE_FACEPAL_LIMITS",
                    "FacePal's limit is ${limit(rule)}; go ${rule.stricter} only",
                )
            }
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            val id = Ids.new("frp", now)
            val status = if (rule.level == "bank") "APPROVED" else "AWAITING_FACEPAL"
            jdbc.sql(
                """
                INSERT INTO fraud_rule_proposals (id, tenant_id, rule_id, proposed_value, currency, status, justification, evidence,
                  proposed_by, approved_by, created_at)
                VALUES (:id, :t, :r, :v, :c, :s, :j, :e, :by, :ok, :now)
                """.trimIndent(),
            ).param("id", id).param("t", tenant).param("r", rule.id).param("v", value).param("c", rule.currency).param("s", status)
                .param("j", p.justification).param("e", p.evidence).param("by", actor.sub).param("ok", c.sub)
                .param("now", Timestamp.from(now)).update()
            if (status == "APPROVED") {
                apply(tenant, rule.id, value, id, now)
            } else {
                // FacePal answers in the bank's tenant file (rule_decisions, ADR-0079). Never the value or who asked.
                log.warn("a model-level rule change waits for FacePal tenant={} rule={} proposal={}", tenant, rule.id, id)
            }
            val answer = linkedMapOf(
                "id" to id,
                "rule_id" to rule.id,
                "proposed_threshold" to threshold(rule, value),
                "proposed_value" to value,
                "currency" to rule.currency,
                "status" to status,
                "justification" to p.justification,
                "evidence" to p.evidence,
                "proposed_by" to actor.sub,
                "approved_by" to c.sub,
                "created_at" to now.toString(),
            ).filterValues { it != null }
            StoredResponse(201, mapper.writeValueAsString(answer))
        }

    /**
     * FD-08, ADR-0079: applies FacePal's answers in the tenant files to the proposals that wait for
     * them, once each. Run at start, as a changed file reaches the engine with a restart. An
     * approval FacePal's own limits refuse stays waiting and is logged.
     */
    fun decide(tx: TransactionTemplate) {
        for ((tenant, decisions) in policies.decisions()) {
            for ((id, approved) in decisions) {
                try {
                    tx.executeWithoutResult { decide(tenant, id, approved) }
                } catch (e: PolicyError) {
                    log.error("an approved rule change is outside FacePal's limits tenant={} proposal={}", tenant, id)
                }
            }
        }
    }

    private fun decide(tenant: String, id: String, approved: Boolean) {
        val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
        val (rule, value) = jdbc.sql(
            """
            UPDATE fraud_rule_proposals SET status = :s, decided_at = :now
            WHERE id = :id AND tenant_id = :t AND status = 'AWAITING_FACEPAL' RETURNING rule_id, proposed_value
            """.trimIndent(),
        ).param("s", if (approved) "APPROVED" else "REJECTED").param("now", Timestamp.from(now)).param("id", id).param("t", tenant)
            .query { rs, _ -> rs.getString(1) to rs.getString(2) }.optional().orElse(null) ?: return
        if (approved) {
            policies.effective(tenant, policies.overrides(tenant) + (rule to value))
            apply(tenant, rule, value, id, now)
        }
        log.info("FacePal answered a rule change tenant={} rule={} proposal={} approved={}", tenant, rule, id, approved)
    }

    private fun apply(tenant: String, ruleId: String, value: String, proposal: String, now: java.time.Instant) {
        jdbc.sql(
            """
            INSERT INTO fraud_rule_overrides (tenant_id, rule_id, value, proposal_id, updated_at) VALUES (:t, :r, :v, :p, :now)
            ON CONFLICT (tenant_id, rule_id) DO UPDATE SET value = :v, proposal_id = :p, updated_at = :now
            """.trimIndent(),
        ).param("t", tenant).param("r", ruleId).param("v", value).param("p", proposal).param("now", Timestamp.from(now)).update()
        event(tenant, ruleId, now)
        policies.forget(tenant)
    }

    /** The value as the tenant file holds it: an amount with two decimals, anything else whole. */
    private fun normalise(rule: RuleDef, p: ProposalCreate): String {
        val raw = when {
            p.proposedValue != null -> {
                if (!VALUE.matches(p.proposedValue)) throw invalid("proposed_value")
                BigDecimal(p.proposedValue)
            }
            p.proposedThreshold != null -> if (rule.unit == "amount") p.proposedThreshold.movePointLeft(2) else p.proposedThreshold
            else -> throw invalid("proposed_value")
        }
        return if (rule.unit == "amount") {
            if (raw.stripTrailingZeros().scale() > 2) throw invalid("proposed_value")
            raw.setScale(2).toPlainString()
        } else {
            if (raw.stripTrailingZeros().scale() > 0) throw invalid("proposed_value")
            raw.toBigInteger().toString()
        }
    }

    /** proposed_threshold, deprecated: never a fraction (an amount in minor units). */
    private fun threshold(rule: RuleDef, value: String): Long =
        if (rule.unit == "amount") BigDecimal(value).movePointRight(2).longValueExact() else value.toLong()

    private fun limit(rule: RuleDef) = rule.read(RiskPolicy.DEFAULTS)

    private fun view(rule: RuleDef, policy: RiskPolicy): Map<String, Any?> {
        val value = rule.read(policy)
        return linkedMapOf(
            "id" to rule.id,
            "description" to rule.description,
            "enabled" to true,
            "value" to value,
            "threshold" to value.takeIf { rule.unit != "amount" }?.toLong(),
            "unit" to rule.unit,
            "currency" to rule.currency,
            "level" to rule.level,
            "stricter" to rule.stricter,
            "facepal_limit" to limit(rule),
        ).filterValues { it != null }
    }

    /** `fraud.rule.changed`: which setting, never its value or who asked. */
    private fun event(tenant: String, ruleId: String, at: java.time.Instant) = outbox.write(
        OutboxEvent(
            "facepal.fraud.v1",
            tenant,
            "$tenant:$ruleId",
            "FRAUD_RULE_CHANGED",
            mapper.writeValueAsString(
                mapOf(
                    "id" to Ids.new("evt"),
                    "occurred_at" to at.toEpochMilli(),
                    "tenant_id" to tenant,
                    "traceparent" to TraceHolder.get(),
                    "type" to "FRAUD_RULE_CHANGED",
                    "rule_id" to ruleId,
                ),
            ),
            TraceHolder.get(),
        ),
    )

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        private val VALUE = Regex("^(0|[1-9][0-9]{0,14})(\\.[0-9]{1,2})?$")

        /** Every setting of ADR-0023 a bank may tune, in the order the dashboard shows them. */
        val CATALOG: List<RuleDef> = listOf(
            RuleDef("bands.medium_from", "Medium band starts at this score", "score", "model", "lower") { "${it.bands.mediumFrom}" },
            RuleDef("bands.high_from", "High band starts at this score", "score", "model", "lower") { "${it.bands.highFrom}" },
            RuleDef("bands.critical_from", "Critical band starts at this score", "score", "model", "lower") { "${it.bands.criticalFrom}" },
            RuleDef("hold_minutes", "How long a High payment waits for the bank", "minutes", "bank", "lower") { "${it.holdMinutes}" },
            RuleDef("block_hours", "How long a Critical device stays blocked", "hours", "bank", "higher") { "${it.blockHours}" },
            RuleDef("rules.velocity_max_10m", "Payments a device may make in 10 minutes", "count", "bank", "lower") {
                "${it.velocityMax10m}"
            },
            RuleDef("rules.velocity_points", "Points added past that number", "points", "bank", "higher") { "${it.velocityPoints}" },
            RuleDef("rules.failed_checks_from", "Failed face checks before FF-08", "count", "bank", "lower") { "${it.failedChecksFrom}" },
            RuleDef("rules.failed_checks_points", "Points for repeated failed checks", "points", "bank", "higher") {
                "${it.failedChecksPoints}"
            },
            RuleDef("rules.takeover_points", "Points for a new device paying a new payee (FF-09)", "points", "bank", "higher") {
                "${it.takeoverPoints}"
            },
            RuleDef("rules.night_points", "Points for a large payment at night", "points", "bank", "higher") { "${it.nightPoints}" },
        ) + RiskPolicy.DEFAULT_LIMITS.keys.sorted().flatMap { cur ->
            fun amount(name: String, text: String, read: (example.facepal.riskengine.policy.Limits) -> BigDecimal) =
                RuleDef("limits.$cur.$name", text, "amount", "bank", "lower", cur) {
                    read(it.limits.getValue(cur)).setScale(2).toPlainString()
                }
            listOf(
                amount("max_payment", "Largest single payment") { it.maxPayment },
                amount("max_daily", "Largest total in a day") { it.maxDaily },
                amount("high_value_from", "Amount from which a new device and new payee is a takeover pattern") { it.highValueFrom },
                amount("new_device_hold_from", "Amount from which a new device's payment is held") { it.newDeviceHoldFrom },
                amount("night_review_from", "Amount from which a night payment adds points") { it.nightReviewFrom },
            )
        }
        val BY_ID = CATALOG.associateBy { it.id }
    }
}
