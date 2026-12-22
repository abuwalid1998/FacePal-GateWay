package example.facepal.dashboardbff.reports

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.dashboardbff.auth.Session
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** One stored run as a page or a sheet (ADR-0072): titles in the reader's language, cells as the run kept them. */
data class ReportDocument(
    val reportId: String,
    val title: String,
    val period: String,
    val watermark: String,
    val headings: List<String>,
    val rows: List<List<String?>>,
    val empty: String,
    val rightToLeft: Boolean,
)

/**
 * Report names, column names and the few words a file needs, English and Arabic. The file is made
 * from the dashboard's own texts: web/dashboard's report-labels test fails when they differ.
 */
class ReportLabels(mapper: ObjectMapper) {
    private val words: Map<String, Map<String, String>> =
        ReportLabels::class.java.getResourceAsStream("/report-labels.json")!!.use { mapper.readValue(it) }

    fun document(
        run: Reports.Run,
        params: Map<String, Any?>,
        columns: List<String>,
        rows: List<List<String?>>,
        language: String,
    ): ReportDocument {
        val w = words.getValue(language)
        val zone = params["time_zone"] as String

        // After Arabic letters a date would be read from the right: marks keep it as it is written.
        fun ltr(v: Any?) = if (language == "ar") "\u200E$v\u200E" else "$v"

        val name = listOfNotNull(params["custom_name"] as String?, w.getValue("rpn.${run.reportId}")).joinToString(": ")
        return ReportDocument(
            reportId = run.reportId,
            title = "${run.reportId} $name",
            period = "${ltr(params["from"])} ${w.getValue("rp.until")} ${ltr(params["to"])} ($zone)",
            watermark =
            w.getValue("rp.watermark")
                .replace("{name}", run.requestedName ?: run.requestedBy)
                .replace("{id}", ltr(run.requestedBy))
                .replace("{time}", ltr(time(run.requestedAt, zone))),
            headings = columns.map { w["col.$it"] ?: it },
            rows = rows,
            empty = w.getValue("rp.empty"),
            rightToLeft = language == "ar",
        )
    }

    /** TX-08 (ADR-0080): the Transactions list as one sheet, with its filters where a report has its period. */
    fun payments(
        s: Session,
        at: Instant,
        zone: String,
        filters: Map<String, String>,
        columns: List<String>,
        rows: List<List<String?>>,
        language: String,
    ): ReportDocument {
        val w = words.getValue(language)
        fun ltr(v: Any?) = if (language == "ar") "\u200E$v\u200E" else "$v"
        return ReportDocument(
            reportId = "Payments",
            title = w.getValue("rpn.payments"),
            period = filters.entries.joinToString(", ") { ltr("${it.key}=${it.value}") },
            watermark =
            w.getValue("rp.watermark")
                .replace("{name}", s.displayName ?: s.userId)
                .replace("{id}", ltr(s.userId))
                .replace("{time}", ltr(time(at, zone))),
            headings = columns.map { w["col.$it"] ?: it },
            rows = rows,
            empty = w.getValue("rp.empty"),
            rightToLeft = language == "ar",
        )
    }

    private fun time(at: Instant, zone: String) = STAMP.withZone(ZoneId.of(zone)).format(at) + " ($zone)"

    companion object {
        val LANGUAGES = setOf("en", "ar")
        private val STAMP = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
    }
}
