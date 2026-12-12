package example.facepal.transactionengine.billing

import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.payments.Payment
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Clock

/** A payment's billed fee as `payment_fees` holds it. */
data class Bill(val quote: FeeQuote, val status: String)

/**
 * The fee ledger (ADR-0036). Called inside the payment's transaction by `Payments` only: [bill]
 * when it moves to FINAL, [adjust] for the EX-09 fix. One row per payment.
 */
class Billing(private val jdbc: JdbcClient, private val schedule: FeeSchedule, private val clock: Clock) {
    /** Bills [p] on FacePal's plan for its merchant; a repeat returns the row already there. */
    fun bill(p: Payment): Bill {
        find(p.id)?.let { return it }
        val q = schedule.quote(p.amount, p.merchantId, p.merchantTenantId, p.tenantId)
        val status = if (q.mismatch == null) "BILLED" else "MISMATCH"
        jdbc
            .sql(
                """
                INSERT INTO payment_fees (payment_id, tenant_id, merchant_tenant_id, merchant_id, amount, currency, fee_plan,
                       rate_percent, fee, share_percent, revenue_share, bank_fee_plan, status, billed_at)
                VALUES (:id, :tenant, :mtenant, :merchant, :amount, :currency, :plan, :rate, :fee, :sharePct, :share, :bankPlan,
                        :status, :now)
                """.trimIndent(),
            ).param("id", p.id)
            .param("tenant", p.tenantId)
            .param("mtenant", p.merchantTenantId)
            .param("merchant", p.merchantId)
            .param("amount", p.amount)
            .param("currency", p.currency)
            .param("plan", q.plan)
            .param("rate", q.ratePercent)
            .param("fee", q.fee)
            .param("sharePct", q.sharePercent)
            .param("share", q.revenueShare)
            .param("bankPlan", q.bankPlan, java.sql.Types.VARCHAR)
            .param("status", status)
            .param("now", Timestamp.from(clock.instant()))
            .update()
        return Bill(q, status)
    }

    /**
     * Bills [p] again on the plan its merchant's bank lists (the EX-09 fix `adjust_fee`).
     * Refused when it was never billed, or the bank lists no plan FacePal has.
     */
    fun adjust(p: Payment): Bill {
        val old = find(p.id) ?: throw ApiProblem(HttpStatus.CONFLICT, "FEE_NOT_BILLED", "the payment has no fee to adjust")
        val q =
            schedule.quoteOnBankPlan(p.amount, p.merchantId, p.merchantTenantId, p.tenantId)
                ?: throw ApiProblem(
                    HttpStatus.CONFLICT,
                    "FEE_PLAN_UNKNOWN",
                    "the merchant's bank lists no fee plan FacePal has for this merchant; resolve or write off instead",
                )
        if (old.status == "ADJUSTED" && old.quote.plan == q.plan) return old
        jdbc
            .sql(
                """
                UPDATE payment_fees SET fee_plan = :plan, rate_percent = :rate, fee = :fee, share_percent = :sharePct,
                       revenue_share = :share, bank_fee_plan = :bankPlan, status = 'ADJUSTED', adjusted_at = :now
                 WHERE payment_id = :id
                """.trimIndent(),
            ).param("plan", q.plan)
            .param("rate", q.ratePercent)
            .param("fee", q.fee)
            .param("sharePct", q.sharePercent)
            .param("share", q.revenueShare)
            .param("bankPlan", q.bankPlan)
            .param("now", Timestamp.from(clock.instant()))
            .param("id", p.id)
            .update()
        return Bill(q, "ADJUSTED")
    }

    fun find(paymentId: String): Bill? = jdbc
        .sql("SELECT * FROM payment_fees WHERE payment_id = :id")
        .param("id", paymentId)
        .query { rs, _ ->
            Bill(
                FeeQuote(
                    plan = rs.getString("fee_plan"),
                    ratePercent = rs.getString("rate_percent"),
                    fee = rs.getString("fee"),
                    sharePercent = rs.getString("share_percent"),
                    revenueShare = rs.getString("revenue_share"),
                    bankPlan = rs.getString("bank_fee_plan"),
                ),
                rs.getString("status"),
            )
        }.optional()
        .orElse(null)
}
