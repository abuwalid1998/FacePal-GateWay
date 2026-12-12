package example.facepal.riskengine.scoring

import example.facepal.riskengine.features.FeatureSpec
import example.facepal.riskengine.model.ModelAnswer
import example.facepal.riskengine.policy.RiskPolicy
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant
import kotlin.math.exp
import kotlin.math.roundToInt

data class Reason(val code: String, val text: String, val points: Int)

data class Decision(
    val score: Int,
    val band: String,
    val action: String,
    val declineCode: String?,
    val holdUntil: Instant?,
    val deviceBlockedUntil: Instant?,
    val fraudType: String?,
    val modelVersion: String,
    val rulesVersion: String,
    val reasons: List<Reason>,
)

/** Everything the rules need that is not a model feature: exact amounts and the device's block. */
data class RuleInputs(
    val amount: BigDecimal,
    val currency: String,
    val priorDaily: BigDecimal,
    val stepUp: Boolean,
    val deviceBlockedUntil: Instant?,
    val now: Instant,
    /** The customer's own limits in this currency (CU-04, ADR-0043); the lower of theirs and the bank's applies. */
    val customer: CustomerLimit? = null,
)

data class CustomerLimit(val maxPayment: BigDecimal, val maxDaily: BigDecimal)

/**
 * Rules first, then the model (ADR-0023). Score = round(100 × probability) + the rules' points,
 * clamped to 0..100, then raised to the highest floor any rule set. The five largest reasons,
 * rule or model, are kept; declines and floors always come first.
 */
class Scorer(private val spec: FeatureSpec) {
    private val idx = spec.names.withIndex().associate { (i, n) -> n to i }

    fun decide(policy: RiskPolicy, f: DoubleArray, r: RuleInputs, model: ModelAnswer?): Decision {
        val limits = policy.limits.getValue(r.currency)
        val pinned = mutableListOf<Reason>() // declines and floors
        val added = mutableListOf<Reason>()
        var declineCode: String? = null
        var fraudType: String? = null

        fun feature(name: String) = f[idx.getValue(name)]
        val newDevice = feature("device_age_hours") < policy.newDeviceHours

        if (r.deviceBlockedUntil != null) {
            declineCode = "DEVICE_BLOCKED"
            pinned += Reason("DEVICE_BLOCKED", "Device blocked after a critical score", 0)
        }
        if (r.amount > limits.maxPayment) {
            declineCode = declineCode ?: "LIMIT_EXCEEDED"
            pinned += Reason("LIMIT_PER_PAYMENT", "Above the bank's limit per payment", 0)
        }
        if (r.priorDaily + r.amount > limits.maxDaily) {
            declineCode = declineCode ?: "LIMIT_EXCEEDED"
            pinned += Reason("LIMIT_DAILY", "Above the bank's daily limit", 0)
        }
        r.customer?.let { c ->
            if (r.amount > c.maxPayment && r.amount <= limits.maxPayment) {
                declineCode = declineCode ?: "LIMIT_EXCEEDED"
                pinned += Reason("LIMIT_CUSTOMER_PER_PAYMENT", "Above the customer's limit per payment", 0)
            }
            if (r.priorDaily + r.amount > c.maxDaily && r.priorDaily + r.amount <= limits.maxDaily) {
                declineCode = declineCode ?: "LIMIT_EXCEEDED"
                pinned += Reason("LIMIT_CUSTOMER_DAILY", "Above the customer's daily limit", 0)
            }
        }
        if (feature("fpid_payments_10m") >= policy.velocityMax10m) {
            added += Reason("VELOCITY_10M", "Several payments in 10 minutes", policy.velocityPoints)
        }
        if (feature("device_failed_checks_1h") >= policy.failedChecksFrom) {
            added += Reason("FAILED_CHECKS_1H", "Repeated failed face checks on this device", policy.failedChecksPoints)
            fraudType = "FF-08"
        }
        if (newDevice && feature("payee_new") == 1.0 && r.amount >= limits.highValueFrom) {
            added += Reason("ACCOUNT_TAKEOVER", "New device, new payee and a high amount", policy.takeoverPoints)
            fraudType = "FF-09"
        }
        if (feature("night") == 1.0 && r.amount >= limits.nightReviewFrom) {
            added += Reason("NIGHT_HIGH_VALUE", "Night-time payment of a high amount", policy.nightPoints)
        }
        val floors = mutableListOf<Pair<Reason, Int>>()
        if (newDevice && r.amount >= limits.newDeviceHoldFrom) {
            floors += Reason("NEW_DEVICE_HIGH_VALUE", "High amount on a device first seen today", 0) to policy.bands.highFrom
        }
        if (model == null) {
            floors += Reason("MODEL_UNAVAILABLE", "Risk model unavailable", 0) to policy.bands.mediumFrom
        }

        val modelScore = model?.let { (it.probability * 100).roundToInt().coerceIn(0, 100) } ?: 0
        val modelReasons = model?.let { modelPoints(it, modelScore) }.orEmpty()
        val raw = (modelScore + added.sumOf { it.points }).coerceIn(0, 100)
        val floor = floors.maxOfOrNull { it.second } ?: 0
        val score = maxOf(raw, floor)
        // The highest floor carries the points it added; the others are listed with none.
        floors.sortedByDescending { it.second }.forEachIndexed { i, (reason, _) ->
            pinned +=
                reason.copy(points = if (i == 0) score - raw else 0)
        }

        val band = policy.bands.of(score)
        var holdUntil: Instant? = null
        var blockedUntil: Instant? = null
        val action = when {
            declineCode != null -> "DECLINE"
            band == "CRITICAL" -> {
                declineCode = "RISK_CRITICAL"
                blockedUntil = r.now.plus(Duration.ofHours(policy.blockHours))
                "DECLINE"
            }
            band == "HIGH" -> {
                holdUntil = r.now.plus(Duration.ofMinutes(policy.holdMinutes))
                "HOLD"
            }
            band == "MEDIUM" && !r.stepUp -> "STEP_UP"
            else -> "APPROVE"
        }
        val reasons = (pinned + (added + modelReasons).sortedByDescending { it.points }).take(5)
        return Decision(
            score, band, action, declineCode, holdUntil, blockedUntil, fraudType,
            model?.version ?: RULES_ONLY, policy.version, reasons,
        )
    }

    /**
     * The model's score above its base rate, split over the features that pushed it up, in
     * proportion to their SHAP contributions ("New device: +22").
     */
    private fun modelPoints(m: ModelAnswer, modelScore: Int): List<Reason> {
        val base = (100.0 / (1.0 + exp(-m.contributions.last()))).roundToInt()
        val up = modelScore - base
        if (up <= 0) return emptyList()
        val positive = spec.names.indices.filter { m.contributions[it] > 0 }
        val total = positive.sumOf { m.contributions[it] }
        return positive
            .map { i -> Reason(spec.names[i], TEXT[spec.names[i]] ?: spec.names[i], (up * m.contributions[i] / total).roundToInt()) }
            .filter { it.points > 0 }
    }

    companion object {
        const val RULES_ONLY = "rules-only"

        val TEXT = mapOf(
            "amount_log10" to "High amount",
            "amount_vs_median_30d" to "Amount far above the customer's usual",
            "fpid_history_30d" to "Little payment history",
            "device_age_hours" to "New device",
            "payee_new" to "Payee not paid before",
            "fpid_payments_10m" to "Several payments in 10 minutes",
            "fpid_payments_24h" to "Many payments today",
            "fpid_amount_24h_log10" to "High spending in 24 hours",
            "device_failed_checks_1h" to "Failed face checks on this device",
            "night" to "Night-time payment",
            "channel_online" to "Online payment",
            "match_margin" to "Face match close to the threshold",
            "deepfake_score" to "Raised deepfake score",
            "merchant_fraud_rate_30d" to "Merchant with recent fraud",
            "merchant_age_days" to "New merchant",
        )
    }
}

/**
 * The BRD's face fraud types for a refused approval or failed check. The server cannot tell a
 * printed photo, a screen and a mask apart until the evidence names the species, so every
 * presentation attack (no pulse, low liveness) is FF-01 for now (stage S open item).
 */
object FaceFraud {
    fun classify(refusalCode: String): String? = when (refusalCode.substringBefore(':')) {
        "EVIDENCE_RPPG_LOW", "EVIDENCE_LIVENESS_LOW" -> "FF-01"
        "EVIDENCE_DEEPFAKE_HIGH" -> "FF-04"
        "EVIDENCE_CAMERA_NOT_REAL" -> "FF-05"
        "EVIDENCE_ATTESTATION_FAILED", "EVIDENCE_DEVICE_ROOTED" -> "FF-06"
        "EVIDENCE_MATCH_LOW" -> "FF-07"
        else -> null
    }

    /** Refusals that count as a failed check on the device (FF-08 velocity). */
    fun counts(refusalCode: String): Boolean = classify(refusalCode) != null
}
