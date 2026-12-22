package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.annotation.JsonDeserialize
import example.facepal.common.Ids
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.OutboxEvent
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.kit.TraceHolder
import example.facepal.riskengine.features.BatchFeatures
import example.facepal.riskengine.features.Calculator
import example.facepal.riskengine.features.FeatureSpec
import example.facepal.riskengine.features.FeatureState
import example.facepal.riskengine.features.PaymentFacts
import example.facepal.riskengine.model.ModelOutcome
import example.facepal.riskengine.model.RiskModel
import example.facepal.riskengine.policy.RiskPolicy
import example.facepal.riskengine.policy.RulePolicies
import example.facepal.riskengine.scoring.CustomerLimit
import example.facepal.riskengine.scoring.Decision
import example.facepal.riskengine.scoring.FaceFraud
import example.facepal.riskengine.scoring.RuleInputs
import example.facepal.riskengine.scoring.Scorer
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Timer
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ExecutorService

/**
 * risk-v1 `FaceCheckContext` (ADR-0040): what the trust engine read from the liveness evidence.
 * Scores and context only. Members past the two scores are optional for older callers.
 */
data class FaceCheckScores(
    val matchScore: Double,
    val deepfakeScore: Double,
    val livenessScore: Double? = null,
    val rppgScore: Double? = null,
    val rppgPulse: Boolean? = null,
    val cameraIntegrity: String? = null,
    val attestation: String? = null,
    val rooted: Boolean? = null,
    val modelVersion: String? = null,
    val sdkVersion: String? = null,
    val deviceModel: String? = null,
    val osVersion: String? = null,
    val durationsMs: Map<String, Long>? = null,
    /** ADR-0062: the rollout version the phone held; a JSON whole number only, never "3" or 1.5. */
    @JsonDeserialize(using = WholeNumber::class)
    val settingsVersion: Int? = null,
) {
    /** The contract's limits on each member; a record outside them is refused. */
    fun valid(): Boolean = listOfNotNull(matchScore, deepfakeScore, livenessScore, rppgScore).all { it in 0.0..1.0 } &&
        (cameraIntegrity == null || cameraIntegrity in setOf("real", "virtual", "unknown")) &&
        (attestation == null || attestation in setOf("passed", "failed", "not_available")) &&
        (modelVersion?.length ?: 0) <= 40 &&
        (sdkVersion?.length ?: 0) <= 20 &&
        (deviceModel?.length ?: 0) <= 64 &&
        (osVersion?.length ?: 0) <= 20 &&
        (settingsVersion ?: 0) >= 0 &&
        (durationsMs ?: emptyMap()).all { (k, v) -> k in STEPS && v >= 0 }

    companion object {
        val STEPS = setOf("capture", "geometry", "rppg", "deepfake", "match", "signing")
    }
}

data class AssessmentRequest(
    val paymentId: String,
    val tenantId: String,
    val merchantId: String,
    val amount: String,
    val currency: String,
    val channel: String,
    val fpid: String,
    val deviceId: String,
    val stepUp: Boolean,
    val faceCheck: FaceCheckScores,
    val customerLimits: CustomerLimitsIn? = null,
    /** ADR-0079: the debited account's fingerprint, matched with the watchlist; never the reference. */
    val accountFingerprint: String? = null,
)

/** risk-v1 `CustomerLimits` (CU-04, ADR-0043): the customer's own limits, decimal strings. */
data class CustomerLimitsIn(val perPayment: String, val perDay: String, val currency: String)

data class FaceCheckFailure(
    val tenantId: String,
    val deviceId: String,
    val code: String,
    val paymentId: String? = null,
    val faceCheck: FaceCheckScores? = null,
)

/**
 * scoreRisk, getRiskAssessment and recordFaceCheckFailure (contracts/openapi/risk-v1.yaml).
 * A decision, its row and its events commit together; the shadow model scores afterwards, off
 * the payment's path.
 */
class Assessments(
    private val jdbc: JdbcClient,
    private val outbox: Outbox,
    private val idempotency: IdempotentResponses,
    private val tx: TransactionTemplate,
    private val spec: FeatureSpec,
    private val policies: RulePolicies,
    private val state: FeatureState,
    private val batch: BatchFeatures,
    private val live: RiskModel,
    private val shadow: RiskModel?,
    private val shadowRunner: ExecutorService,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    meters: MeterRegistry,
    private val faceChecks: FaceChecks,
    private val alerts: Alerts,
    private val watchlists: Watchlists,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val calculator = Calculator(spec)
    private val scorer = Scorer(spec)
    private val timer = Timer.builder("facepal.risk.assessment").publishPercentiles(0.5, 0.95, 0.99).register(meters)
    private val meters = meters

    fun assess(key: String, body: AssessmentRequest, fingerprint: String): StoredResponse {
        var job: Runnable? = null
        val started = System.nanoTime()
        val answer = idempotency.execute("assessment", key, body.tenantId, fingerprint) {
            val policy = policies.of(body.tenantId) ?: throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TENANT_UNKNOWN", "no such bank")
            if (body.currency !in policy.limits) {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "CURRENCY_UNSUPPORTED", "no risk limits for ${body.currency}")
            }
            // Milliseconds: what the database keeps, so a stored answer and a read-back agree.
            val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val amount = BigDecimal(body.amount)
            val snap = state.read(body.fpid, body.deviceId, body.merchantId, body.paymentId, now)
            val features = calculator.compute(
                PaymentFacts(
                    now,
                    amount,
                    body.channel,
                    body.faceCheck.matchScore,
                    policy.minMatch.toDouble(),
                    body.faceCheck.deepfakeScore,
                ),
                snap.history,
                batch.forMerchant(body.merchantId),
            )
            val outcome = live.score(features, body.paymentId)
            val modelAnswer = (outcome as? ModelOutcome.Scored)?.answer
            if (outcome is ModelOutcome.Unavailable) log.warn("risk model unavailable reason={}", outcome.reason)
            val inputs =
                RuleInputs(
                    amount,
                    body.currency,
                    priorDaily(snap.history.payments, now),
                    body.stepUp,
                    snap.deviceBlockedUntil,
                    now,
                    // Only limits in the payment's currency bind it.
                    body.customerLimits?.takeIf {
                        it.currency == body.currency
                    }?.let { CustomerLimit(BigDecimal(it.perPayment), BigDecimal(it.perDay)) },
                )
            val d = scorer.decide(policy, features, inputs, modelAnswer)

            // A step-up is not a payment yet: the next approval of the same payment is scored afresh.
            if (d.action != "STEP_UP") state.recordPayment(body.fpid, body.deviceId, body.merchantId, body.paymentId, amount, now)
            d.deviceBlockedUntil?.let { state.blockDevice(body.deviceId, it, now) }

            val bank = policy.limits.getValue(body.currency)
            val applied =
                AppliedLimits(
                    inputs.customer?.maxPayment?.min(bank.maxPayment) ?: bank.maxPayment,
                    inputs.customer?.maxDaily?.min(bank.maxDaily) ?: bank.maxDaily,
                    inputs.priorDaily + amount,
                )
            val view = store(body, d, now, applied)
            faceChecks.recordAssessed(body, d, now)
            events(body, d, features, now, modelAnswer?.latencyMs ?: (outcome as ModelOutcome.Unavailable).latencyMs)
            raiseAlert(body, d, now)
            watchlistHit(body, d, now)
            if (shadow != null) job = Runnable { shadowScore(policy, body, features, inputs, d) }
            meters.counter(
                "facepal.risk.decisions",
                "band",
                d.band,
                "action",
                d.action,
                "model",
                if (modelAnswer ==
                    null
                ) {
                    "unavailable"
                } else {
                    "live"
                },
            ).increment()
            StoredResponse(201, mapper.writeValueAsString(view))
        }
        job?.let { shadowRunner.submit(it) }
        timer.record(Duration.ofNanos(System.nanoTime() - started))
        return answer
    }

    fun latest(paymentId: String): Map<String, Any?> = jdbc
        .sql("SELECT * FROM risk_assessments WHERE payment_id = :p ORDER BY assessed_at DESC, id DESC LIMIT 1")
        .param("p", paymentId)
        .query { rs, _ ->
            view(
                rs.getString("payment_id"), rs.getString("tenant_id"), rs.getInt("score"), rs.getString("band"), rs.getString("action"),
                rs.getString(
                    "decline_code",
                ),
                rs.getTimestamp("hold_until")?.toInstant(), rs.getTimestamp("device_blocked_until")?.toInstant(),
                rs.getString("fraud_type"), rs.getString("model_version"), rs.getString("rules_version"),
                mapper.readValue(rs.getString("reasons"), List::class.java), rs.getTimestamp("assessed_at").toInstant(),
            )
        }.optional().orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "ASSESSMENT_NOT_FOUND", "no assessment for this payment") }

    /**
     * gateway-v1 getPaymentRisk (FD-02): the payment's latest assessment, for the payer's bank
     * only. Reasons as the BRD shows them ("New device: +22") and with their codes and points.
     */
    fun riskFor(tenant: String, paymentId: String): Map<String, Any?> = jdbc
        .sql("SELECT * FROM risk_assessments WHERE payment_id = :p AND tenant_id = :t ORDER BY assessed_at DESC, id DESC LIMIT 1")
        .param("p", paymentId)
        .param("t", tenant)
        .query { rs, _ ->
            val reasons = mapper.readValue(rs.getString("reasons"), List::class.java).filterIsInstance<Map<*, *>>().take(5)
            mapOf(
                "score" to rs.getInt("score"),
                "band" to rs.getString("band"),
                "model_version" to rs.getString("model_version"),
                "reasons" to reasons.map { "${it["text"]}: +${it["points"]}" },
                "reason_details" to reasons.map { mapOf("code" to it["code"], "text" to it["text"], "points" to it["points"]) },
                "action" to rs.getString("action"),
                "rules_version" to rs.getString("rules_version"),
                "assessed_at" to rs.getTimestamp("assessed_at").toInstant().toString(),
            )
        }.optional().orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "ASSESSMENT_NOT_FOUND", "no assessment for this payment") }

    fun recordFailure(key: String, body: FaceCheckFailure, fingerprint: String): StoredResponse =
        idempotency.execute("face-check-failure", key, body.tenantId, fingerprint) {
            val policy = policies.of(body.tenantId) ?: throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TENANT_UNKNOWN", "no such bank")
            val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
            val type = FaceFraud.classify(body.code)
            if (type == null) {
                // A record that could not be read is still a failed check, with no FF code (ADR-0040).
                if (body.code.startsWith("EVIDENCE_")) faceChecks.recordRefused(body, null, now)
                return@execute StoredResponse(
                    202,
                    mapper.writeValueAsString(
                        mapOf(
                            "counted" to false,
                            "failed_checks_1h" to state.failures(body.deviceId, now),
                        ),
                    ),
                )
            }
            val n = state.recordFailure(body.deviceId, "fc:${body.paymentId ?: "-"}:$key", now)
            val reported = if (n >= policy.failedChecksFrom) "FF-08" else type
            faceChecks.recordRefused(body, reported, now)
            outbox.write(
                OutboxEvent(
                    "facepal.face_check.v1",
                    body.tenantId,
                    body.deviceId,
                    "FACE_CHECK_COMPLETED",
                    json(
                        base(body.tenantId, "FACE_CHECK_COMPLETED", now) +
                            mapOf(
                                "payment_id" to body.paymentId,
                                "device_id" to body.deviceId,
                                "result" to "failed",
                                "fraud_type" to type,
                                // ADR-0062: the rollout version the phone held, when its evidence was read.
                                "settings_version" to body.faceCheck?.settingsVersion,
                            ),
                    ),
                    TraceHolder.get(),
                ),
            )
            if (n == policy.failedChecksFrom) {
                alerts.raise(
                    AlertFacts(
                        body.tenantId,
                        "FACE_CHECKS_REPEATED",
                        "P2",
                        paymentId = body.paymentId,
                        deviceId = body.deviceId,
                        fraudType = "FF-08",
                    ),
                    now,
                )
            }
            meters.counter("facepal.risk.face_check_failures", "fraud_type", type).increment()
            StoredResponse(202, mapper.writeValueAsString(mapOf("counted" to true, "fraud_type" to reported, "failed_checks_1h" to n)))
        }

    private fun priorDaily(payments: List<example.facepal.riskengine.features.PriorPayment>, now: Instant): BigDecimal =
        payments.filter { it.at.isAfter(now.minus(Duration.ofHours(24))) }.fold(BigDecimal.ZERO) { a, p -> a + p.amount }

    /** The limits an assessment applied in the payment's currency and the day's total with it (RP-28). */
    private data class AppliedLimits(val perPayment: BigDecimal, val daily: BigDecimal, val dailyTotal: BigDecimal)

    private fun store(b: AssessmentRequest, d: Decision, now: Instant, limits: AppliedLimits): Map<String, Any?> {
        val reasons = d.reasons.map { mapOf("code" to it.code, "text" to it.text, "points" to it.points) }
        jdbc.sql(
            """
            INSERT INTO risk_assessments (id, payment_id, tenant_id, score, band, action, decline_code, hold_until,
              device_blocked_until, fraud_type, model_version, rules_version, reasons, assessed_at, amount, currency, merchant_id,
              limit_per_payment, limit_daily, daily_total)
            VALUES (:id, :p, :t, :score, :band, :action, :decline, :hold, :blocked, :ff, :model, :rules, :reasons, :at, :amount,
              :currency, :merchant, :lpp, :ld, :total)
            """.trimIndent(),
        ).param("id", Ids.new("ra")).param("p", b.paymentId).param("t", b.tenantId).param("score", d.score).param("band", d.band)
            .param("action", d.action).param("decline", d.declineCode).param("hold", d.holdUntil?.let(Timestamp::from))
            .param("blocked", d.deviceBlockedUntil?.let(Timestamp::from)).param("ff", d.fraudType).param("model", d.modelVersion)
            .param("rules", d.rulesVersion).param("reasons", mapper.writeValueAsString(reasons)).param("at", Timestamp.from(now))
            .param("amount", BigDecimal(b.amount)).param("currency", b.currency).param("merchant", b.merchantId)
            .param("lpp", limits.perPayment).param("ld", limits.daily).param("total", limits.dailyTotal)
            .update()
        return view(
            b.paymentId, b.tenantId, d.score, d.band, d.action, d.declineCode, d.holdUntil, d.deviceBlockedUntil,
            d.fraudType, d.modelVersion, d.rulesVersion, reasons, now,
        )
    }

    private fun events(b: AssessmentRequest, d: Decision, features: DoubleArray, now: Instant, modelMs: Long) {
        val trace = TraceHolder.get()
        outbox.write(
            OutboxEvent(
                "facepal.risk.v1",
                b.tenantId,
                b.paymentId,
                "RISK_SCORED",
                json(
                    base(b.tenantId, "RISK_SCORED", now) + mapOf(
                        "payment_id" to b.paymentId,
                        "station" to "gateway",
                        "amount" to b.amount,
                        "currency" to b.currency,
                        "score" to d.score,
                        "band" to d.band,
                        "model_version" to d.modelVersion,
                        "reasons" to d.reasons.map { "${it.text}: +${it.points}" },
                    ),
                ),
                trace,
            ),
        )
        outbox.write(
            OutboxEvent(
                "facepal.risk_decision_log.v1",
                b.tenantId,
                b.paymentId,
                "DECISION_LOGGED",
                json(
                    base(b.tenantId, "DECISION_LOGGED", now) + mapOf(
                        "payment_id" to b.paymentId,
                        "feature_set" to spec.featureSet,
                        "features" to features.toList(),
                        "score" to d.score,
                        "band" to d.band,
                        "action" to d.action,
                        "model_version" to d.modelVersion,
                        "model_latency_ms" to modelMs,
                    ),
                ),
                trace,
            ),
        )
    }

    /** ADR-0041: Critical is P1, High is P2, kept in the queue with the payment's facts. */
    private fun raiseAlert(b: AssessmentRequest, d: Decision, now: Instant) {
        val (type, priority) = when (d.band) {
            "CRITICAL" -> "RISK_CRITICAL" to "P1"
            "HIGH" -> "RISK_HIGH" to "P2"
            else -> return
        }
        alerts.raise(
            AlertFacts(
                b.tenantId, type, priority, b.paymentId, b.deviceId, b.fpid, b.merchantId, d.score, d.band, d.action, d.fraudType,
                amount = b.amount, currency = b.currency,
            ),
            now,
        )
    }

    /** FD-07: a watched FPID, device, account or merchant raises a P2 alert; a step-up waits for its answer. */
    private fun watchlistHit(b: AssessmentRequest, d: Decision, now: Instant) {
        if (d.action == "STEP_UP") return
        val kind = watchlists.match(b.tenantId, b.fpid, b.deviceId, b.merchantId, b.accountFingerprint, now) ?: return
        alerts.raise(
            AlertFacts(
                b.tenantId, "WATCHLIST_HIT", "P2", b.paymentId, b.deviceId, b.fpid, b.merchantId, d.score, d.band, d.action,
                d.fraudType, watchlistKind = kind,
                accountFingerprint = b.accountFingerprint.takeIf { kind == "account" }, amount = b.amount, currency = b.currency,
            ),
            now,
        )
    }

    /** The shadow model scores with the same rules; its answer is logged, never used (ADR-0023). */
    private fun shadowScore(policy: RiskPolicy, b: AssessmentRequest, features: DoubleArray, inputs: RuleInputs, live: Decision) {
        try {
            val outcome = shadow!!.score(features, b.paymentId)
            val extra = when (outcome) {
                is ModelOutcome.Scored -> {
                    val s = scorer.decide(policy, features, inputs, outcome.answer)
                    mapOf(
                        "shadow_model_version" to outcome.answer.version,
                        "shadow_score" to s.score,
                        "shadow_band" to s.band,
                        "shadow_latency_ms" to outcome.answer.latencyMs,
                    )
                }
                is ModelOutcome.Unavailable -> mapOf("shadow_error" to outcome.reason, "shadow_latency_ms" to outcome.latencyMs)
            }
            tx.executeWithoutResult {
                outbox.write(
                    OutboxEvent(
                        "facepal.risk_decision_log.v1",
                        b.tenantId,
                        b.paymentId,
                        "SHADOW_SCORED",
                        json(
                            base(b.tenantId, "SHADOW_SCORED", clock.instant()) + mapOf(
                                "payment_id" to b.paymentId,
                                "feature_set" to spec.featureSet,
                                "score" to live.score,
                                "band" to live.band,
                                "model_version" to live.modelVersion,
                            ) + extra,
                        ),
                    ),
                )
            }
            meters.counter("facepal.risk.shadow", "result", if (outcome is ModelOutcome.Scored) "scored" else "unavailable").increment()
        } catch (e: Exception) {
            log.warn("shadow scoring failed: {}", e.javaClass.simpleName)
        }
    }

    private fun base(tenant: String, type: String, at: Instant) = mapOf(
        "id" to Ids.new("evt"),
        "occurred_at" to at.toEpochMilli(),
        "tenant_id" to tenant,
        "traceparent" to TraceHolder.get(),
        "type" to type,
    )

    private fun json(m: Map<String, Any?>) = mapper.writeValueAsString(m)

    private fun view(
        paymentId: String,
        tenant: String,
        score: Int,
        band: String,
        action: String,
        decline: String?,
        hold: Instant?,
        blocked: Instant?,
        ff: String?,
        model: String,
        rules: String,
        reasons: List<*>,
        at: Instant,
    ): Map<String, Any?> = linkedMapOf(
        "payment_id" to paymentId, "tenant_id" to tenant, "score" to score, "band" to band, "action" to action,
        "decline_code" to decline, "hold_until" to hold?.toString(), "device_blocked_until" to blocked?.toString(), "fraud_type" to ff,
        "model_version" to model, "rules_version" to rules, "reasons" to reasons, "assessed_at" to at.toString(),
    ).filterValues { it != null }
}

/** An integer the way JSON writes one: a string, a fraction or a value past Int is refused. */
class WholeNumber : com.fasterxml.jackson.databind.JsonDeserializer<Int>() {
    override fun deserialize(p: com.fasterxml.jackson.core.JsonParser, ctxt: com.fasterxml.jackson.databind.DeserializationContext): Int {
        if (p.currentToken != com.fasterxml.jackson.core.JsonToken.VALUE_NUMBER_INT ||
            p.numberType != com.fasterxml.jackson.core.JsonParser.NumberType.INT
        ) {
            return ctxt.handleUnexpectedToken(Int::class.java, p) as Int
        }
        return p.intValue
    }
}
