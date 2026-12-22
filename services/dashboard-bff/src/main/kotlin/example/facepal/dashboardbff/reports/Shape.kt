package example.facepal.dashboardbff.reports

import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.math.BigDecimal

/** One condition on a column of the base report; several must all hold. */
data class Filter(val column: String, val op: String, val value: String)

/**
 * What a custom report does to the rows of the catalogue report it is made from (RP-F6, ADR-0073):
 * keep the rows that pass [filters], then either show [columns], or make one row per value of
 * [groupBy] with the number of rows and the total of each column in [sums]. It only ever sees the
 * base report's rows, so it can show nothing the base report hides. Totals are decimal, never float.
 */
data class Shape(
    val columns: List<String> = emptyList(),
    val filters: List<Filter> = emptyList(),
    val groupBy: List<String> = emptyList(),
    val sums: List<String> = emptyList(),
) {
    /** Refuses a shape [def] cannot give, with the rule that was broken. */
    fun check(def: ReportDef) {
        (
            columns + groupBy + sums + filters.map {
                it.column
            }
            ).firstOrNull { it !in def.columns }?.let { bad("${def.id} has no column $it") }
        listOf(columns, groupBy, sums).forEach { if (it.toSet().size != it.size) bad("a column is named once") }
        if (groupBy.isEmpty()) {
            if (columns.isEmpty()) bad("choose at least one column, or columns to group by")
            if (sums.isNotEmpty()) bad("totals need a column to group by")
        } else {
            if (columns.isNotEmpty()) bad("a grouped report shows its groups and totals; leave columns out")
            if (sums.any { it in groupBy }) bad("a column is grouped by or totalled, not both")
            sums.firstOrNull { it !in SUMMABLE }?.let { bad("$it cannot be added up") }
            if ("currency" in def.columns && "currency" !in groupBy && sums.any { it in MONEY }) {
                bad("amounts are added up per currency: group by currency too")
            }
        }
        if (filters.size > MAX_FILTERS) bad("at most $MAX_FILTERS filters")
        filters.forEach {
            if (it.op !in OPS) bad("a filter is one of ${OPS.joinToString()}")
            if (it.value.isBlank() || it.value.length > MAX_VALUE) bad("a filter's value is 1 to $MAX_VALUE characters")
        }
    }

    fun apply(def: ReportDef, rows: List<List<String?>>): Pair<List<String>, List<List<String?>>> {
        val at = def.columns.withIndex().associate { it.value to it.index }
        val kept = rows.filter { r -> filters.all { passes(it, r[at.getValue(it.column)]) } }
        if (groupBy.isEmpty()) return columns to kept.map { r -> columns.map { r[at.getValue(it)] } }
        val totals = kept.groupBy { r -> groupBy.map { r[at.getValue(it)] } }
        return groupBy + ROW_COUNT + sums to
            totals.map { (key, group) -> key + group.size.toString() + sums.map { c -> total(group.map { it[at.getValue(c)] }) } }
    }

    private fun total(cells: List<String?>): String? {
        val numbers = cells.filterNotNull().map {
            it.toBigDecimalOrNull() ?: throw ApiProblem(HttpStatus.BAD_GATEWAY, "UNEXPECTED_REPORT", "a cell to add up is not a number")
        }
        return numbers.takeIf { it.isNotEmpty() }?.fold(BigDecimal.ZERO, BigDecimal::add)?.toPlainString()
    }

    /** Numbers compare as numbers; dates and codes as text, which is also their order in time. An empty cell passes only "is not". */
    private fun passes(f: Filter, cell: String?): Boolean {
        if (cell == null) return f.op == "ne"
        val a = cell.toBigDecimalOrNull()
        val b = f.value.toBigDecimalOrNull()
        val order = if (a != null && b != null) a.compareTo(b) else cell.compareTo(f.value)
        return when (f.op) {
            "eq" -> order == 0
            "ne" -> order != 0
            "gte" -> order >= 0
            "lte" -> order <= 0
            else -> cell.contains(f.value, ignoreCase = true)
        }
    }

    private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

    companion object {
        const val ROW_COUNT = "row_count"
        val OPS = listOf("eq", "ne", "contains", "gte", "lte")
        private const val MAX_FILTERS = 5
        private const val MAX_VALUE = 80

        /** Amounts in the row's currency. */
        val MONEY =
            setOf(
                "credited_value", "payment_value", "refund_value", "fees", "net", "revenue_share", "facepal_net", "amount",
                "amount_requested", "amount_returned", "confirmed_value", "value_saved", "value_lost",
            )

        /** Columns whose total means something: never a rate, a percentile, an age or a peak. */
        val SUMMABLE =
            MONEY +
                setOf(
                    "payments", "credited", "failed", "in_progress", "over_10s", "open", "past_due", "closed", "resolved", "written_off",
                    "within_service_level", "outside_service_level", "refunds", "disputes", "closed_in_time", "requests",
                    "approved_by_checker", "checks", "passed", "step_up", "blocked", "failed_capture", "failed_geometry", "failed_rppg",
                    "failed_deepfake", "failed_match", "failed_signing", "attempts", "fraud_attempts", "count", "alerts",
                    "past_resolution_due", "confirmed_payments", "saved_payments", "stepped_up", "held", "declined", "hits",
                    "payments_checked", "declined_per_payment", "declined_daily", "declined_customer_per_payment",
                    "declined_customer_daily", "breaches", "limits_not_recorded", "new_fpids", "idplus_linked", "idplus_not_linked",
                    "devices_added", "reenrolments_requested", "devices_reenrolled", "facepal_records", "matched", "breaks",
                    "missing_in_iburaq", "missing_in_facepal", "missing_in_bank", "missing_in_acquirer", "amount_differs",
                    "fee_differences", "incidents",
                    "minutes_affected", "sign_ins", "role_changes",
                )
    }
}
