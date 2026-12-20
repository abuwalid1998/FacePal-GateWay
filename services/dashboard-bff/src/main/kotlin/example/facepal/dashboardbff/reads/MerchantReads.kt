package example.facepal.dashboardbff.reads

import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reads.Reads.Companion.checkId
import example.facepal.dashboardbff.reads.Reads.Companion.items
import example.facepal.dashboardbff.reads.Reads.Companion.keep
import example.facepal.dashboardbff.reads.Reads.Companion.pick
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.math.BigDecimal
import java.time.YearMonth
import java.time.ZoneOffset

/**
 * The Merchants module's reads (ME-01, ME-02, ADR-0044): the bank's merchants from the merchant
 * API through gateway-v1, joined to the billing month's figures from the lakehouse model the
 * merchant statement uses, so the totals here are the statement's. The module needs
 * `transactions.view`; the bank's alerts on a merchant need `fraud_scores.view`. Merchant data
 * is not customer data: nothing is masked, nothing is audited as an unmasked view, and every
 * answer is rebuilt from an allow-list, so no IBAN, webhook URL or customer field can pass.
 */
@Component
class MerchantReads(
    private val reads: Reads,
    private val fraud: FraudReads,
    private val policy: Policy,
    private val customRoles: CustomRoles,
) {
    /** ME-01: a page of merchants with the month's figures, and the month's totals by currency. */
    fun list(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val month = month(query["month"])
        val body = reads.ask("/merchants", pick(query, LIST_QUERY))
        val act = activity(month)
        val lines = act?.let { lines(it) }.orEmpty()
        val byMerchant = lines.groupBy { it["merchant_id"] }
        return mapOf(
            "month" to month,
            "generated_at" to act?.get("generated_at"),
            "activity_available" to (act != null),
            "items" to items(body).map { m -> merchant(m) + figures(byMerchant[m["id"]]) },
            "totals" to totals(lines),
            "next_cursor" to body["next_cursor"],
        ).filterValues { it != null }
    }

    /** ME-02: one merchant with its figures, the bank's alerts on it and what may be done now. */
    fun detail(s: Session, id: String, query: Map<String, String?>): Map<String, Any?> {
        checkId(id)
        reads.allowed(s, VIEW)
        val month = month(query["month"])
        val row = reads.ask("/merchants/$id", emptyList())
        val act = activity(month)
        val alerts = if (reads.may(s, "fraud_scores.view")) {
            items(fraud.alerts(s, mapOf("merchant_id" to id, "limit" to "20")))
        } else {
            null
        }
        return merchant(row) + figures(act?.let { lines(it) }?.filter { it["merchant_id"] == id }) + mapOf(
            "month" to month,
            "generated_at" to act?.get("generated_at"),
            "activity_available" to (act != null),
            "suspension" to (row["suspension"] as? Map<*, *>)?.let { suspension(it) },
            "suspensions" to list(row["suspensions"]).map { suspension(it) },
            "payment_counts" to (row["payment_counts"] as? Map<*, *>)?.entries
                ?.filter { (k, v) -> k is String && k in STATUSES && v is Number }
                ?.associate { (k, v) -> k as String to (v as Number).toLong() },
            "recent_refunds" to list(row["recent_refunds"]).map { keep(it, REFUND) },
            "fraud_alerts" to alerts,
            "allowed_actions" to actions(s, row),
        ).filterValues { it != null }
    }

    /** ME-02: the merchant's own payment requests; the detail's counts link here. */
    fun payments(s: Session, id: String, query: Map<String, String?>): Map<String, Any?> {
        checkId(id)
        reads.allowed(s, VIEW)
        val body = reads.ask("/merchants/$id/payments", pick(query, PAYMENT_QUERY))
        return mapOf("items" to items(body).map { keep(it, PAYMENT) }, "next_cursor" to body["next_cursor"])
    }

    /** The month's figures, or null while the lakehouse cannot answer: the list still works. */
    private fun activity(month: String): Map<String, Any?>? = try {
        reads.ask("/merchant-activity", listOf("month" to month))
    } catch (e: ApiProblem) {
        if (e.status == HttpStatus.BAD_GATEWAY) null else throw e
    }

    private fun lines(act: Map<String, Any?>): List<Map<String, Any?>> = items(act).map { keep(it, LINE) }

    /** The merchant's lines (one per currency) and its highest risk level among them. */
    private fun figures(lines: List<Map<String, Any?>>?): Map<String, Any?> {
        if (lines.isNullOrEmpty()) return emptyMap()
        val risk = lines.mapNotNull { it["risk_level"] as? String }.maxByOrNull { RISK.indexOf(it) }
        return mapOf("activity" to lines, "risk_level" to risk).filterValues { it != null }
    }

    /** ME-01: the month's totals over every line of the statement model, decimal by decimal; ME-02: its disputes (ADR-0063). */
    private fun totals(lines: List<Map<String, Any?>>): List<Map<String, Any?>> = lines.groupBy { it["currency"] as? String }
        .filterKeys { it != null }
        .toSortedMap(compareBy { it })
        .map { (currency, ls) ->
            fun sum(k: String) = ls.fold(BigDecimal.ZERO) { a, l -> a + ((l[k] as? String)?.let(::BigDecimal) ?: BigDecimal.ZERO) }
                .setScale(2)
                .toPlainString()
            fun count(k: String) = ls.sumOf { (it[k] as? Number)?.toLong() ?: 0L }
            linkedMapOf(
                "currency" to currency,
                "payments" to count("payments"),
                "payment_value" to sum("payment_value"),
                "refunds" to count("refunds"),
                "refund_value" to sum("refund_value"),
                "fees" to sum("fees"),
                "net" to sum("net"),
                "disputes" to count("disputes"),
            )
        }

    private fun actions(s: Session, row: Map<String, Any?>): List<String> {
        val candidates = when {
            row["status"] == "ACTIVE" -> listOf("suspend_merchant")
            row["suspension"] is Map<*, *> -> listOf("reinstate_merchant")
            else -> emptyList()
        }
        val user = customRoles.user(s)
        return candidates.filter { policy.act(user, it).allow }
    }

    private fun merchant(row: Map<String, Any?>) = keep(row, MERCHANT)

    private fun suspension(m: Map<*, *>) = keep(m.entries.associate { (k, v) -> k.toString() to v }, SUSPENSION)

    private fun list(v: Any?): List<Map<String, Any?>> =
        (v as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { m -> m.entries.associate { (k, x) -> k.toString() to x } }

    private fun month(raw: String?): String {
        if (raw.isNullOrBlank()) return YearMonth.now(ZoneOffset.UTC).toString()
        if (!MONTH.matches(raw)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "month is like 2026-12")
        return raw
    }

    companion object {
        private const val VIEW = "transactions.view"
        private val MONTH = Regex("^[0-9]{4}-(0[1-9]|1[0-2])$")
        private val RISK = listOf("low", "medium", "high")
        private val LIST_QUERY = listOf("status", "q", "limit", "cursor")
        private val PAYMENT_QUERY = listOf("status", "from", "to", "limit", "cursor")
        private val MERCHANT =
            setOf("id", "name", "masked_account", "category_code", "fee_plan", "status", "onboarded_at", "terminals")
        private val LINE =
            setOf(
                "merchant_id", "currency", "payments", "payment_value", "refunds", "refund_value", "fees", "net", "refund_rate",
                "risk_level", "disputes", "dispute_rate",
            )
        private val SUSPENSION = setOf("id", "merchant_id", "reason", "created_at", "created_by", "approved_by", "lifted_at", "lifted_by")
        private val REFUND = setOf("refund_id", "payment_id", "amount", "currency", "status", "created_at")
        private val PAYMENT =
            setOf(
                "request_id", "payment_id", "terminal_id", "amount", "currency", "status", "reason_code", "end_to_end_id", "created_at",
                "updated_at",
            )

        /** gateway-v1 MerchantPaymentStatus. */
        private val STATUSES =
            setOf(
                "CREATED", "AUTHORISED", "HELD", "SUBMITTED", "SENT", "UNKNOWN", "CREDITED", "FINAL", "DECLINED", "REJECTED", "EXPIRED",
                "CANCELLED", "REFUNDED",
            )
    }
}
