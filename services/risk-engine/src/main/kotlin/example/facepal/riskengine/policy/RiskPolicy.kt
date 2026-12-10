package example.facepal.riskengine.policy

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File
import java.math.BigDecimal
import java.security.MessageDigest

data class Bands(val mediumFrom: Int = 40, val highFrom: Int = 70, val criticalFrom: Int = 90) {
    fun of(score: Int): String = when {
        score >= criticalFrom -> "CRITICAL"
        score >= highFrom -> "HIGH"
        score >= mediumFrom -> "MEDIUM"
        else -> "LOW"
    }
}

/** Per currency, decimal amounts. */
data class Limits(
    val maxPayment: BigDecimal,
    val maxDaily: BigDecimal,
    /** New device + new payee from this amount: account takeover pattern (FF-09). */
    val highValueFrom: BigDecimal,
    /** A device seen for less than a day paying this much is held at least. */
    val newDeviceHoldFrom: BigDecimal,
    val nightReviewFrom: BigDecimal,
)

/** One bank's risk settings (tenants/<bank>.yaml, `risk`), checked against FacePal's limits. */
data class RiskPolicy(
    val tenantId: String,
    val bands: Bands = Bands(),
    val holdMinutes: Long = 15,
    val blockHours: Long = 24,
    val velocityMax10m: Int = 3,
    val velocityPoints: Int = 20,
    val failedChecksFrom: Int = 3,
    val failedChecksPoints: Int = 25,
    val takeoverPoints: Int = 30,
    val nightPoints: Int = 10,
    val newDeviceHours: Double = 24.0,
    val limits: Map<String, Limits> = DEFAULT_LIMITS,
    /** face_check.min_match: the match margin is measured from it. */
    val minMatch: BigDecimal = BigDecimal("0.90"),
) {
    /** Changes whenever the bank's settings change, so every decision names the rules it used. */
    val version: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256").digest(toString().toByteArray())
        "rules/1+$tenantId." + digest.take(3).joinToString("") { "%02x".format(it) }
    }

    companion object {
        /** FacePal's defaults; a bank may only lower them. Declared before DEFAULTS, which uses them. */
        val DEFAULT_LIMITS: Map<String, Limits> = mapOf(
            "ILS" to limits("5000.00", "10000.00", "1000.00", "2000.00", "500.00"),
            "USD" to limits("1400.00", "2800.00", "280.00", "560.00", "140.00"),
            "EUR" to limits("1300.00", "2600.00", "260.00", "520.00", "130.00"),
            "JOD" to limits("1000.00", "2000.00", "200.00", "400.00", "100.00"),
        )

        val DEFAULTS = RiskPolicy("default")

        private fun limits(a: String, b: String, c: String, d: String, e: String) =
            Limits(BigDecimal(a), BigDecimal(b), BigDecimal(c), BigDecimal(d), BigDecimal(e))
    }
}

class PolicyError(message: String) : IllegalArgumentException(message)

/**
 * Loads every bank's `risk` block. A bank may make FacePal stricter, never looser (ADR-0023):
 * - bands move down only: Medium from 30 to 40, High from 55 to 70, Critical from 80 to 90;
 * - a hold lasts 5 to 15 minutes; a Critical block lasts at least 24 hours;
 * - limits and amounts may only be lowered;
 * - rule points may only be raised, and rule thresholds only lowered.
 *
 * Anything else stops the service from starting.
 */
object TenantPolicies {
    fun load(dir: File): Map<String, RiskPolicy> {
        val yaml = ObjectMapper(YAMLFactory())
        return (dir.listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
            .map { yaml.readTree(it) }
            .filter { it.hasNonNull("id") }
            .associate { it["id"].asText() to parse(it["id"].asText(), it["risk"], it["face_check"]) }
    }

    fun parse(tenant: String, node: JsonNode?, faceCheck: JsonNode?): RiskPolicy {
        val d = RiskPolicy.DEFAULTS
        val minMatch = faceCheck?.get("min_match")?.let { BigDecimal(it.asText()) } ?: d.minMatch
        if (node == null || node.isNull) return d.copy(tenantId = tenant, minMatch = minMatch)

        fun int(path: String, default: Int, range: IntRange): Int {
            val v = at(node, path) ?: return default
            if (!v.isInt || v.asInt() !in range) throw PolicyError("$tenant: risk.$path must be a whole number in $range")
            return v.asInt()
        }
        val b = d.bands
        val bands =
            Bands(
                int("bands.medium_from", b.mediumFrom, 30..40),
                int("bands.high_from", b.highFrom, 55..70),
                int(
                    "bands.critical_from",
                    b.criticalFrom,
                    80..90,
                ),
            )
        if (!(bands.mediumFrom < bands.highFrom && bands.highFrom < bands.criticalFrom)) throw PolicyError("$tenant: risk.bands must rise")

        val limits = RiskPolicy.DEFAULT_LIMITS.mapValues { (currency, def) ->
            val n = node["limits"]?.get(currency)
            fun amount(name: String, default: BigDecimal): BigDecimal {
                val v = n?.get(name) ?: return default
                if (!v.isTextual ||
                    !AMOUNT.matches(v.asText())
                ) {
                    throw PolicyError("$tenant: risk.limits.$currency.$name must be a decimal string")
                }
                val a = BigDecimal(v.asText())
                if (a.signum() <= 0 ||
                    a > default
                ) {
                    throw PolicyError("$tenant: risk.limits.$currency.$name must be above 0 and at most $default")
                }
                return a
            }
            Limits(
                amount("max_payment", def.maxPayment),
                amount("max_daily", def.maxDaily),
                amount("high_value_from", def.highValueFrom),
                amount("new_device_hold_from", def.newDeviceHoldFrom),
                amount("night_review_from", def.nightReviewFrom),
            )
        }
        node["limits"]?.fieldNames()?.forEach {
            if (it !in
                RiskPolicy.DEFAULT_LIMITS
            ) {
                throw PolicyError("$tenant: risk.limits.$it: FacePal has no limits for this currency")
            }
        }

        return RiskPolicy(
            tenantId = tenant,
            bands = bands,
            holdMinutes = int("hold_minutes", d.holdMinutes.toInt(), 5..15).toLong(),
            blockHours = int("block_hours", d.blockHours.toInt(), 24..720).toLong(),
            velocityMax10m = int("rules.velocity_max_10m", d.velocityMax10m, 1..d.velocityMax10m),
            velocityPoints = int("rules.velocity_points", d.velocityPoints, d.velocityPoints..100),
            failedChecksFrom = int("rules.failed_checks_from", d.failedChecksFrom, 1..d.failedChecksFrom),
            failedChecksPoints = int("rules.failed_checks_points", d.failedChecksPoints, d.failedChecksPoints..100),
            takeoverPoints = int("rules.takeover_points", d.takeoverPoints, d.takeoverPoints..100),
            nightPoints = int("rules.night_points", d.nightPoints, d.nightPoints..100),
            limits = limits,
            minMatch = minMatch,
        )
    }

    private fun at(node: JsonNode, path: String): JsonNode? = path.split('.').fold(node as JsonNode?) { n, k -> n?.get(k) }

    private val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
}
