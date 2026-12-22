package example.facepal.fpidvault.customers

import example.facepal.common.Money
import example.facepal.fpidvault.tenants.TenantDirectory
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.math.BigDecimal

/**
 * What a customer's FacePal limits may be at most (CU-04, ADR-0043). The same ceiling holds
 * wherever limits are set: at enrolment and when the dashboard changes them.
 */
class LimitCeiling(private val tenants: TenantDirectory, private val caps: Map<String, IburaqCap>) {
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

    /** 422 naming the ceiling when [each] or [day] is above it. */
    fun refuseAbove(tenantId: String, each: Money, day: Money) {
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
}
