package example.facepal.riskengine

import example.facepal.riskengine.policy.RiskPolicy
import example.facepal.riskengine.policy.TenantPolicies
import example.facepal.riskengine.scoring.CustomerLimit
import example.facepal.riskengine.scoring.FaceFraud
import example.facepal.riskengine.scoring.RuleInputs
import example.facepal.riskengine.scoring.Scorer
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Duration
import java.time.Instant

class ScorerTest {
    private val spec = Fixtures.spec
    private val scorer = Scorer(spec)
    private val policy = RiskPolicy.DEFAULTS.copy(tenantId = "t")
    private val now = Instant.parse("2026-12-10T09:00:00Z")

    /** A known customer on a known device, by day, paying a regular shop. */
    private fun features(vararg set: Pair<String, Double>): DoubleArray {
        val f = mutableMapOf(
            "amount_log10" to 1.6, "amount_vs_median_30d" to 1.0, "fpid_history_30d" to 20.0, "device_age_hours" to 720.0,
            "payee_new" to 0.0, "fpid_payments_10m" to 0.0, "fpid_payments_24h" to 1.0, "fpid_amount_24h_log10" to 1.5,
            "device_failed_checks_1h" to 0.0, "night" to 0.0, "channel_online" to 0.0, "match_margin" to 0.06,
            "deepfake_score" to 0.01, "merchant_fraud_rate_30d" to 0.0, "merchant_age_days" to 300.0,
        )
        set.forEach { (k, v) -> f[k] = v }
        return DoubleArray(spec.names.size) { f.getValue(spec.names[it]) }
    }

    private fun inputs(
        amount: String = "40.00",
        prior: String = "0.00",
        stepUp: Boolean = false,
        blocked: Instant? = null,
        customer: CustomerLimit? = null,
    ) = RuleInputs(BigDecimal(amount), "ILS", BigDecimal(prior), stepUp, blocked, now, customer)

    @Test
    fun `each band triggers its action`() {
        val low = scorer.decide(policy, features(), inputs(), Fixtures.answer(0.05))
        assertEquals(Triple(5, "LOW", "APPROVE"), Triple(low.score, low.band, low.action))

        val medium = scorer.decide(policy, features(), inputs(), Fixtures.answer(0.45, "night" to 0.5))
        assertEquals("MEDIUM" to "STEP_UP", medium.band to medium.action)
        val afterStepUp = scorer.decide(policy, features(), inputs(stepUp = true), Fixtures.answer(0.45))
        assertEquals("APPROVE", afterStepUp.action)

        val high = scorer.decide(policy, features(), inputs(), Fixtures.answer(0.75))
        assertEquals("HOLD", high.action)
        assertEquals(now.plus(Duration.ofMinutes(15)), high.holdUntil)

        val critical = scorer.decide(policy, features(), inputs(), Fixtures.answer(0.93))
        assertEquals(listOf("CRITICAL", "DECLINE", "RISK_CRITICAL"), listOf(critical.band, critical.action, critical.declineCode))
        assertEquals(now.plus(Duration.ofHours(24)), critical.deviceBlockedUntil)
        assertEquals("lgbm-test", critical.modelVersion)
    }

    @Test
    fun `a bank's own bands decide`() {
        val strict = TenantPolicies.load(Fixtures.tenantsDir).getValue("sbkb")
        assertEquals("STEP_UP", scorer.decide(strict, features(), inputs(), Fixtures.answer(0.36)).action)
        assertEquals("APPROVE", scorer.decide(policy, features(), inputs(), Fixtures.answer(0.36)).action)
        assertEquals(now.plus(Duration.ofMinutes(10)), scorer.decide(strict, features(), inputs(), Fixtures.answer(0.66)).holdUntil)
    }

    @Test
    fun `model points follow the SHAP contributions and read like the BRD`() {
        // Base rate sigmoid(-3.5) = 3; score 60 -> 57 points split 2:1.
        val d = scorer.decide(
            policy,
            features(),
            inputs(),
            Fixtures.answer(
                0.60,
                "device_age_hours" to 2.0,
                "payee_new" to 1.0,
                "night" to -0.5,
            ),
        )
        assertEquals(listOf("device_age_hours" to 38, "payee_new" to 19), d.reasons.map { it.code to it.points })
        assertEquals("New device", d.reasons[0].text)
    }

    @Test
    fun `CU-04 the customer's own limits decline below the bank's, named as the customer's`() {
        val own = CustomerLimit(BigDecimal("500.00"), BigDecimal("2000.00"))
        val each = scorer.decide(policy, features(), inputs(amount = "500.01", customer = own), Fixtures.answer(0.01))
        assertEquals("DECLINE" to "LIMIT_EXCEEDED", each.action to each.declineCode)
        assertEquals("LIMIT_CUSTOMER_PER_PAYMENT", each.reasons.first().code)
        val day = scorer.decide(policy, features(), inputs(amount = "100.00", prior = "1900.01", customer = own), Fixtures.answer(0.01))
        assertEquals("LIMIT_CUSTOMER_DAILY", day.reasons.first().code)
        assertEquals("APPROVE", scorer.decide(policy, features(), inputs(amount = "500.00", customer = own), Fixtures.answer(0.01)).action)
        // Above the bank's limit per payment too: the bank's reason comes first, the customer's is not repeated.
        val both = scorer.decide(policy, features(), inputs(amount = "5000.01", customer = own), Fixtures.answer(0.01))
        assertEquals("LIMIT_PER_PAYMENT", both.reasons.first().code)
        assertFalse(both.reasons.any { it.code == "LIMIT_CUSTOMER_PER_PAYMENT" })
    }

    @Test
    fun `limits decline whatever the score`() {
        val perPayment = scorer.decide(policy, features(), inputs(amount = "5000.01"), Fixtures.answer(0.01))
        assertEquals("DECLINE" to "LIMIT_EXCEEDED", perPayment.action to perPayment.declineCode)
        assertEquals("LIMIT_PER_PAYMENT", perPayment.reasons.first().code)
        assertNull(perPayment.deviceBlockedUntil)
        val daily = scorer.decide(policy, features(), inputs(amount = "100.00", prior = "9900.01"), Fixtures.answer(0.01))
        assertEquals("LIMIT_DAILY", daily.reasons.first().code)
        assertEquals(
            "APPROVE",
            scorer.decide(policy, features(), inputs(amount = "100.00", prior = "9900.00"), Fixtures.answer(0.01)).action,
        )
    }

    @Test
    fun `account takeover pattern adds points and is FF-09`() {
        val f = features("device_age_hours" to 0.5, "payee_new" to 1.0)
        val d = scorer.decide(policy, f, inputs(amount = "1200.00"), Fixtures.answer(0.30))
        assertEquals(60, d.score)
        assertEquals("FF-09", d.fraudType)
        assertEquals("ACCOUNT_TAKEOVER" to 30, d.reasons.first().code to d.reasons.first().points)
        // Below the high-value amount: no takeover rule.
        assertNull(scorer.decide(policy, f, inputs(amount = "999.99"), Fixtures.answer(0.30)).fraudType)
    }

    @Test
    fun `a high amount on a new device is held at least`() {
        val d = scorer.decide(policy, features("device_age_hours" to 3.0), inputs(amount = "2000.00"), Fixtures.answer(0.02))
        assertEquals(70, d.score)
        assertEquals("HOLD", d.action)
        assertEquals("NEW_DEVICE_HIGH_VALUE" to 68, d.reasons.first().code to d.reasons.first().points)
    }

    @Test
    fun `velocity, failed checks and night rules`() {
        val d = scorer.decide(
            policy,
            features("fpid_payments_10m" to 3.0, "device_failed_checks_1h" to 3.0, "night" to 1.0),
            inputs(amount = "600.00"),
            Fixtures.answer(0.04),
        )
        assertEquals(4 + 20 + 25 + 10, d.score)
        assertEquals("FF-08", d.fraudType)
        assertEquals(listOf("FAILED_CHECKS_1H", "VELOCITY_10M", "NIGHT_HIGH_VALUE"), d.reasons.take(3).map { it.code })
    }

    @Test
    fun `without the model the score is rules only and at least Medium`() {
        val d = scorer.decide(policy, features(), inputs(), null)
        assertEquals(listOf(40, "MEDIUM", "STEP_UP", "rules-only"), listOf(d.score, d.band, d.action, d.modelVersion))
        assertEquals("MODEL_UNAVAILABLE" to 40, d.reasons.first().code to d.reasons.first().points)
        assertEquals("APPROVE", scorer.decide(policy, features(), inputs(stepUp = true), null).action)
    }

    @Test
    fun `a blocked device is declined and the block is not extended`() {
        val d = scorer.decide(policy, features(), inputs(blocked = now.plusSeconds(3600)), Fixtures.answer(0.01))
        assertEquals("DECLINE" to "DEVICE_BLOCKED", d.action to d.declineCode)
        assertNull(d.deviceBlockedUntil)
    }

    @Test
    fun `never more than five reasons, pinned ones first`() {
        val d = scorer.decide(
            policy,
            features(
                "fpid_payments_10m" to 4.0,
                "device_failed_checks_1h" to 5.0,
                "night" to 1.0,
                "device_age_hours" to 1.0,
                "payee_new" to 1.0,
            ),
            inputs(amount = "5500.00"),
            Fixtures.answer(0.5, "amount_log10" to 1.0, "night" to 1.0, "deepfake_score" to 1.0, "match_margin" to 1.0),
        )
        assertEquals(5, d.reasons.size)
        assertEquals("LIMIT_PER_PAYMENT", d.reasons[0].code)
        assertTrue(d.score <= 100)
    }

    @Test
    fun `face fraud codes`() {
        assertEquals(
            listOf("FF-01", "FF-01", "FF-04", "FF-05", "FF-06", "FF-06", "FF-07", null, null),
            listOf(
                "EVIDENCE_RPPG_LOW", "EVIDENCE_LIVENESS_LOW", "EVIDENCE_DEEPFAKE_HIGH", "EVIDENCE_CAMERA_NOT_REAL",
                "EVIDENCE_ATTESTATION_FAILED", "EVIDENCE_DEVICE_ROOTED", "EVIDENCE_MATCH_LOW", "REPLAY", "EXPIRED",
            ).map(FaceFraud::classify),
        )
    }
}
