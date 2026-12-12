package example.facepal.transactionengine.billing

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode

/** A fee worked out for one payment (ADR-0036). Amounts are decimal strings, rates percentages. */
data class FeeQuote(
    val plan: String,
    val ratePercent: String,
    val fee: String,
    val sharePercent: String,
    val revenueShare: String,
    /** The plan the merchant's bank lists for the merchant; null when it lists none. */
    val bankPlan: String?,
) {
    /** EX-09's reason, or null when FacePal's plan is the bank's. */
    val mismatch: String?
        get() =
            when (bankPlan) {
                null -> "fee_plan_missing"
                plan -> null
                else -> "fee_plan_differs"
            }
}

/**
 * Fee plans, merchants' plans and banks' billing terms (ADR-0036), read once at start:
 * `platform/billing/fee-plans.yaml`, `fee_plan` in the merchants file and `billing` in each
 * tenant file. Anything missing or out of range stops the engine, so no payment can reach
 * FINAL unbillable. The arithmetic is [BigDecimal], half-even to two places; never a float.
 */
class FeeSchedule(
    private val plans: Map<String, BigDecimal>,
    private val merchantPlans: Map<String, String>,
    private val shares: Map<String, BigDecimal>,
    private val bankPlans: Map<String, Map<String, String>>,
) {
    companion object {
        val MIN_RATE = BigDecimal("0.75")
        val MAX_RATE = BigDecimal("1.00")
        private val HUNDRED = BigDecimal(100)
        private val PERCENT = Regex("^(0|[1-9][0-9]{0,2})\\.[0-9]{2}$")

        fun load(feePlansFile: String, merchantsFile: String, tenantsDir: String): FeeSchedule {
            val yaml = ObjectMapper(YAMLFactory())
            val plans =
                yaml.readTree(File(feePlansFile)).path("plans").properties().associate { (name, p) ->
                    val rate = percent(p.path("rate_percent"), "fee plan $name: rate_percent")
                    require(rate in MIN_RATE..MAX_RATE) { "fee plan $name: rate_percent must be 0.75 to 1.00" }
                    name to rate
                }
            require(plans.isNotEmpty()) { "$feePlansFile: no fee plans" }
            val merchantPlans =
                yaml.readTree(File(merchantsFile)).path("merchants").associate { m ->
                    val id = m.path("id").asText()
                    val plan = m.path("fee_plan").asText()
                    require(plan in plans) { "merchant $id: fee_plan '$plan' is not a fee plan" }
                    id to plan
                }
            val tenants = (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: error("no tenants at $tenantsDir"))
            val shares = mutableMapOf<String, BigDecimal>()
            val bankPlans = mutableMapOf<String, Map<String, String>>()
            for (f in tenants) {
                val t = yaml.readTree(f)
                val id = t.path("id").asText()
                val b = t.path("billing")
                val share = percent(b.path("revenue_share_percent"), "tenant $id: billing.revenue_share_percent")
                require(share <= HUNDRED) { "tenant $id: billing.revenue_share_percent must be 0 to 100" }
                shares[id] = share
                bankPlans[id] = b.path("merchant_plans").properties().associate { (m, plan) -> m to plan.asText() }
            }
            return FeeSchedule(plans, merchantPlans, shares, bankPlans)
        }

        private fun percent(n: JsonNode, what: String): BigDecimal {
            require(n.isTextual && PERCENT.matches(n.asText())) { "$what must be a decimal string such as \"20.00\"" }
            return BigDecimal(n.asText())
        }

        /** [amount] × [percent] ÷ 100, half-even to two places. */
        fun part(amount: BigDecimal, percent: BigDecimal): BigDecimal = amount.multiply(percent).divide(HUNDRED, 2, RoundingMode.HALF_EVEN)
    }

    /** The fee on FacePal's plan for the merchant; the payer's bank ([payerTenant]) earns the share. */
    fun quote(amount: String, merchantId: String, merchantTenant: String, payerTenant: String): FeeQuote {
        val plan = merchantPlans[merchantId] ?: error("merchant $merchantId has no fee plan")
        return quoteOn(plan, amount, merchantId, merchantTenant, payerTenant)
    }

    /** The fee on the plan the merchant's bank lists (the EX-09 fix); null when it lists none FacePal knows. */
    fun quoteOnBankPlan(amount: String, merchantId: String, merchantTenant: String, payerTenant: String): FeeQuote? {
        val plan = bankPlans[merchantTenant]?.get(merchantId)?.takeIf { it in plans } ?: return null
        return quoteOn(plan, amount, merchantId, merchantTenant, payerTenant)
    }

    private fun quoteOn(plan: String, amount: String, merchantId: String, merchantTenant: String, payerTenant: String): FeeQuote {
        val rate = plans.getValue(plan)
        val share = shares[payerTenant] ?: error("bank $payerTenant has no billing terms")
        val fee = part(BigDecimal(amount), rate)
        return FeeQuote(
            plan = plan,
            ratePercent = rate.toPlainString(),
            fee = fee.toPlainString(),
            sharePercent = share.toPlainString(),
            revenueShare = part(fee, share).toPlainString(),
            bankPlan = bankPlans[merchantTenant]?.get(merchantId),
        )
    }
}
