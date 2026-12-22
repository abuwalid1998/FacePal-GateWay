package example.facepal.dashboardbff.reports

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.admin.badRequest
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.reads.Reads
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Clock
import java.time.temporal.ChronoUnit
import java.util.concurrent.Semaphore

/**
 * TX-08 (ADR-0080): the Transactions list as a CSV or Excel file, newest first, with the filters
 * and columns on the page, masked as the page is for this user. The file is made while the user
 * waits and is not kept. Two are made at a time in each replica, so files cannot fill its memory.
 */
@Component
class PaymentExport(
    private val reads: Reads,
    private val approvals: ExportApprovals,
    private val settings: Settings,
    private val audit: AuditLog,
    private val clock: Clock,
    mapper: ObjectMapper,
) {
    private val labels = ReportLabels(mapper)
    private val slots = Semaphore(2)

    fun file(s: Session, query: Map<String, String?>): Reports.StoredFile {
        approvals.permitted(s)
        val language = query["lang"] ?: "en"
        if (language !in ReportLabels.LANGUAGES) throw badRequest("INVALID_REQUEST", "lang is en or ar")
        val params = params(query)
        check(params)
        if (!slots.tryAcquire()) {
            throw ApiProblem(
                HttpStatus.TOO_MANY_REQUESTS,
                "EXPORT_BUSY",
                "other exports are running",
            )
        }
        try {
            return make(s, params, language)
        } finally {
            slots.release()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun make(s: Session, params: Map<String, Any?>, language: String): Reports.StoredFile {
        val columns = params["columns"] as List<String>
        val filters = params["filters"] as Map<String, String>
        // Without an approval, one row more than the limit says enough.
        val most = if (approvals.approved(s, TARGET, params)) Reports.MAX_ROWS else minOf(approvals.limit(s.tenant), Reports.MAX_ROWS)
        val rows = ArrayList<List<String?>>()
        var masked = true
        var cursor: String? = null
        do {
            val page = reads.page(s, filters + mapOf("limit" to PAGE.toString(), "cursor" to cursor))
            masked = page["masked"] as Boolean
            (page["items"] as List<Map<String, Any?>>).forEach { p -> rows += columns.map { p[FIELDS.getValue(it)] as? String } }
            if (rows.size > Reports.MAX_ROWS) {
                throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TOO_MANY_ROWS", "over ${Reports.MAX_ROWS} rows; narrow the filters")
            }
            if (rows.size > most) approvals.require(s, TARGET, params, rows.size)
            cursor = page["next_cursor"] as? String
        } while (cursor != null)

        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        val zone = (settings.zone(s.tenant) ?: Settings.DEFAULT_ZONE).id
        val csv = params["format"] == Reports.CSV
        val bytes =
            if (csv) {
                val title = "FacePal payments" + filters.entries.joinToString("") { " ${it.key}=${it.value}" }
                Reports.csv(title, Reports.watermark(s.displayName, s.userId, now), columns, rows).toByteArray()
            } else {
                XlsxFile.render(labels.payments(s, now, zone, filters, columns, rows, language))
            }
        // The search box is free text and could hold a name or a phone number: the log says only that it was used.
        val seen = filters.mapValues { (k, v) -> if (k == "q") "set" else v }
        // Written before a byte leaves, so no file is without its entry.
        val what = mapOf("rows" to rows.size, "format" to params["format"], "columns" to columns, "filters" to seen)
        audit.append(s.tenant, s.userId, s.roles, "payments.export", TARGET, "OK", unmasked = !masked, change = Change(null, what))
        return Reports.StoredFile(
            "payments_${now.toString().replace(":", "").removeSuffix("Z")}.${params["format"]}",
            if (csv) "text/csv;charset=UTF-8" else XlsxFile.MEDIA_TYPE,
            bytes,
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
        )
    }

    companion object {
        const val TARGET = "payments"
        private const val PAGE = 500

        /** The columns a file may have, by the name in it, and the field each one shows. */
        val FIELDS =
            linkedMapOf(
                "payment_id" to "id", "status" to "status", "amount" to "amount", "currency" to "currency",
                "merchant_id" to "merchant_id", "created_at" to "created_at", "end_to_end_id" to "end_to_end_id", "channel" to "channel",
                "customer_fpid" to "customer_fpid", "masked_account" to "masked_account",
            )
        private val FILTERS = listOf("q", "status", "merchant_id", "amount_min", "amount_max", "from", "to")

        /** What identifies one export, the same for the file and for the approval asked for it. */
        fun params(query: Map<String, String?>): Map<String, Any?> = mapOf(
            "format" to (query["format"] ?: Reports.CSV),
            "columns" to (query["columns"]?.split(',') ?: FIELDS.keys.toList()),
            "filters" to Reads.pick(query, FILTERS).toMap(),
        )

        fun check(params: Map<String, Any?>) {
            params.keys.firstOrNull { it !in setOf("format", "columns", "filters") }
                ?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
            if (params["format"] !in setOf(Reports.CSV, "xlsx")) throw badRequest("INVALID_PARAMETER:format", "format is csv or xlsx")
            val columns = params["columns"] as? List<*>
            if (columns.isNullOrEmpty() || columns.any { it !in FIELDS } || columns.toSet().size != columns.size) {
                throw badRequest("INVALID_PARAMETER:columns", "columns are ${FIELDS.keys.joinToString()}, each once")
            }
            val filters = params["filters"] as? Map<*, *>
            if (filters == null || filters.any { (k, v) -> k !in FILTERS || v !is String || v.isBlank() || v.length > 200 }) {
                throw badRequest("INVALID_PARAMETER:filters", "filters are ${FILTERS.joinToString()}")
            }
        }
    }
}
