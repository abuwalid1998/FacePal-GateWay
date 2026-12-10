package example.facepal.riskengine.features

import java.math.BigDecimal
import java.math.MathContext
import java.time.Duration
import java.time.Instant
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/** One prior payment by the same FPID. Amounts stay decimal; only derived features are doubles. */
data class PriorPayment(val at: Instant, val amount: BigDecimal)

/** What the engine knows before scoring a payment (realtime state from Redis). */
data class History(
    /** The FPID's prior payments within the history window, oldest first. */
    val payments: List<PriorPayment>,
    /** When the FPID last paid this merchant, if within the state's memory. */
    val lastPaidMerchant: Instant?,
    val deviceFirstSeen: Instant?,
    val deviceFailures: List<Instant>,
)

/** The payment itself, from the request and the bank's face check thresholds. */
data class PaymentFacts(
    val at: Instant,
    val amount: BigDecimal,
    val channel: String,
    val matchScore: Double,
    val minMatch: Double,
    val deepfakeScore: Double,
)

/** The daily merchant features from Feast; -1 means unknown. */
data class BatchValues(val merchantFraudRate30d: Double = UNKNOWN, val merchantAgeDays: Double = UNKNOWN) {
    companion object {
        const val UNKNOWN = -1.0
    }
}

/**
 * Computes risk-features/1 exactly as ml/risk/facepal_risk/features.py does; both are checked
 * against ml/features/golden.jsonl.
 */
class Calculator(private val spec: FeatureSpec) {
    fun compute(p: PaymentFacts, h: History, b: BatchValues): DoubleArray {
        val horizon = p.at.minus(Duration.ofDays(spec.historyDays))
        val prior = h.payments.filter { it.at.isAfter(horizon) && !it.at.isAfter(p.at) }.sortedBy { it.at }
        val recent = prior.takeLast(spec.historyPayments).map { it.amount }
        fun since(d: Duration) = prior.filter { it.at.isAfter(p.at.minus(d)) }.map { it.amount }
        val last24h = since(Duration.ofHours(24))
        val payeeNew = h.lastPaidMerchant == null || !h.lastPaidMerchant.isAfter(p.at.minus(Duration.ofDays(spec.payeeDays)))
        val age = h.deviceFirstSeen?.let { min(Duration.between(it, p.at).toMillis() / 3_600_000.0, spec.deviceAgeHours) } ?: 0.0
        val hourAgo = p.at.minus(Duration.ofHours(1))
        val failed = h.deviceFailures.count { it.isAfter(hourAgo) && !it.isAfter(p.at) }
        val localHour = p.at.atZone(spec.zone).hour
        val amount = p.amount.toDouble()

        val values = mapOf(
            "amount_log10" to log10(1.0 + amount),
            "amount_vs_median_30d" to if (recent.isEmpty()) BatchValues.UNKNOWN else amount / median(recent).toDouble(),
            "fpid_history_30d" to min(prior.size, spec.historyPayments).toDouble(),
            "device_age_hours" to age,
            "payee_new" to if (payeeNew) 1.0 else 0.0,
            "fpid_payments_10m" to since(Duration.ofMinutes(10)).size.toDouble(),
            "fpid_payments_24h" to last24h.size.toDouble(),
            "fpid_amount_24h_log10" to log10(1.0 + last24h.fold(BigDecimal.ZERO, BigDecimal::add).toDouble()),
            "device_failed_checks_1h" to failed.toDouble(),
            "night" to if (localHour < 6) 1.0 else 0.0,
            "channel_online" to if (p.channel == "online") 1.0 else 0.0,
            "match_margin" to max(0.0, p.matchScore - p.minMatch),
            "deepfake_score" to p.deepfakeScore,
            "merchant_fraud_rate_30d" to b.merchantFraudRate30d,
            "merchant_age_days" to b.merchantAgeDays,
        )
        require(values.keys == spec.names.toSet()) { "the engine computes ${values.keys}, the spec names ${spec.names}" }
        return DoubleArray(spec.names.size) { values.getValue(spec.names[it]) }
    }

    companion object {
        fun median(values: List<BigDecimal>): BigDecimal {
            val s = values.sorted()
            val mid = s.size / 2
            return if (s.size % 2 == 1) s[mid] else s[mid - 1].add(s[mid]).divide(BigDecimal(2), MathContext.DECIMAL128)
        }
    }
}
