package example.facepal.dashboardbff.reports

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.DateTimeException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/** One report of the BRD catalogue. [source] is where its figures come from; null until that service exists. */
data class ReportDef(
    val id: String,
    val group: String,
    val permission: String,
    val source: String?,
    val columns: List<String> = emptyList(),
) {
    val regulatory: Boolean get() = permission == "reports.regulatory"
}

/** [customId]: a saved report of the user's own, made from [reportId] (RP-F6). */
data class RunRequest(
    val reportId: String,
    val from: String,
    val to: String,
    val timeZone: String? = null,
    val merchantId: String? = null,
    val customId: String? = null,
)

/**
 * Reports (BRD 'Report catalogue', RP-F1 and RP-F3 to RP-F5, ADR-0030). The policy decides who may
 * run each report; payment reports come from gateway-v1 `getReportData` as aggregates, the access
 * review and audit extract from this BFF's own tables. Every file carries the requester's name and
 * the time at its top and bottom (RP-F3) and is kept with its SHA-256 (RP-F4, RP-F5). Columns are
 * allow-listed per report: a column the gateway adds is refused, never shown.
 */
@Component
class Reports(
    private val jdbc: JdbcClient,
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val gateway: GatewayClient,
    private val audit: AuditLog,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val settings: Settings,
    private val custom: CustomReports,
    private val approvals: ExportApprovals,
) {
    private val labels = ReportLabels(mapper)

    /** The catalogue, cut to the reports this user's roles may run. */
    fun catalogue(s: Session): Map<String, Any?> {
        val user = customRoles.user(s)
        val may = CATALOGUE.map { it.permission }.toSet().associateWith { policy.view(user, it).allow }
        return mapOf(
            "items" to
                CATALOGUE.filter { may[it.permission] == true }.map {
                    mapOf(
                        "id" to it.id,
                        "group" to it.group,
                        "available" to (it.source != null),
                        "regulatory" to it.regulatory,
                        "columns" to it.columns,
                        "summable" to it.columns.filter { c -> c in Shape.SUMMABLE },
                    )
                },
        )
    }

    fun run(s: Session, idempotencyKey: String, req: RunRequest): Map<String, Any?> {
        if (idempotencyKey.isBlank() || idempotencyKey.length > 255) bad("Idempotency-Key is 1 to 255 characters")
        return shown(s, make(s, idempotencyKey, req), withData = true)
    }

    /** Makes and keeps the run, or finds the one [idempotencyKey] already made; schedules call it directly (ADR-0074). */
    fun make(s: Session, idempotencyKey: String, req: RunRequest): Run {
        val def = runnable(s, req.reportId)
        val params = params(req, settings.zone(s.tenant) ?: Settings.DEFAULT_ZONE)
        val saved = req.customId?.let { custom.find(s.tenant, s.userId, it) }
        if (saved != null && saved.reportId != def.id) bad("that custom report is made from ${saved.reportId}")
        val how = saved?.let { mapOf("custom_id" to it.id, "custom_name" to it.name, "shape" to it.shape) }.orEmpty()
        val paramsJson = mapper.writeValueAsString(params + how)
        val id = "rpr_" + sha256("${s.tenant}\u0000${s.userId}\u0000$idempotencyKey").take(24)
        find(s, id)?.let { existing ->
            if (existing.reportId != def.id || existing.params != paramsJson) {
                throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
            }
            return existing
        }
        val now = clock.instant().truncatedTo(ChronoUnit.SECONDS)
        // generated_at: when the source worked out the figures (for RP-21 to RP-24, the lakehouse
        // build, ADR-0039), shown with the run so its age is visible.
        val (baseColumns, baseRows, generatedAt) =
            when (def.source) {
                "gateway" -> fromGateway(def, params)
                else -> fromBff(s, def, params, now).let { Triple(it.first, it.second, null) }
            }
        if (baseRows.size > MAX_ROWS) {
            throw ApiProblem(HttpStatus.UNPROCESSABLE_ENTITY, "TOO_MANY_ROWS", "over $MAX_ROWS rows; choose a shorter period")
        }
        val (columns, rows) = saved?.shape?.apply(def, baseRows) ?: (baseColumns to baseRows)
        val watermark = watermark(s, now)
        val title = "FacePal ${def.id}${saved?.let {
            " (${it.name})"
        } ?: ""} from ${params["from"]} to ${params["to"]} (${params["time_zone"]})"
        val csv = csv(title, watermark, columns, rows)
        val hash = MessageDigest.getInstance("SHA-256").digest(csv.toByteArray()).joinToString("") { "%02x".format(it) }
        val keep = now.atOffset(ZoneOffset.UTC).let { if (def.regulatory) it.plusYears(10) else it.plusMonths(13) }.toInstant()
        jdbc
            .sql(
                """
                INSERT INTO report_runs (id, tenant_id, report_id, params, requested_by, requested_name, roles, requested_at, row_count,
                                         data, file_csv, sha256, regulatory, keep_until)
                VALUES (:id, :t, :r, :p, :u, :name, :roles, :now, :n, :data, :csv, :hash, :reg, :keep)
                ON CONFLICT (id) DO NOTHING
                """.trimIndent(),
            ).param("id", id)
            .param("t", s.tenant)
            .param("r", def.id)
            .param("p", paramsJson)
            .param("u", s.userId)
            .param("name", s.displayName)
            .param("roles", s.roles.joinToString(","))
            .param("now", Timestamp.from(now))
            .param("n", rows.size)
            .param("data", mapper.writeValueAsString(mapOf("columns" to columns, "rows" to rows, "generated_at" to generatedAt)))
            .param("csv", csv)
            .param("hash", hash)
            .param("reg", def.regulatory)
            .param("keep", Timestamp.from(keep))
            .update()
        audit.append(s.tenant, s.userId, s.roles, "report.run", "${def.id}:$id", "OK")
        // RP-F5: files past their keeping time go as new ones arrive.
        jdbc.sql("DELETE FROM report_runs WHERE keep_until < :now").param("now", Timestamp.from(now)).update()
        return find(s, id)!!
    }

    /** A run with what this user may do about its file: `allowed`, `needs_approval` (BR-11) or `denied` (ADR-0080). */
    private fun shown(s: Session, run: Run, withData: Boolean) = run.view(withData) + ("export" to approvals.state(s, run.id, run.rowCount))

    /** The report [id], when this user's roles may run it and it has a source. */
    fun runnable(s: Session, id: String): ReportDef {
        val def = CATALOGUE.firstOrNull { it.id == id } ?: throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such report")
        permitted(s, def)
        if (def.source == null) throw ApiProblem(HttpStatus.CONFLICT, "REPORT_NOT_AVAILABLE", "this report comes with a later release")
        return def
    }

    /** The user's own runs and the scheduled ones made for a role they hold and may still read, newest first. */
    fun history(s: Session): Map<String, Any?> {
        val may = CATALOGUE.map { it.permission }.toSet().associateWith { policy.view(customRoles.user(s), it).allow }
        val open = CATALOGUE.filter { may[it.permission] == true }.map { it.id }.toSet()
        return mapOf(
            "items" to
                jdbc
                    .sql(
                        """
                        $SELECT WHERE tenant_id = :t AND (requested_by = :u
                          OR id IN (SELECT run_id FROM report_run_readers WHERE role IN (:roles)))
                        ORDER BY requested_at DESC, id DESC LIMIT 50
                        """.trimIndent(),
                    ).param("t", s.tenant)
                    .param("u", s.userId)
                    .param("roles", families(s))
                    .query { rs, _ -> row(rs) }
                    .list()
                    .filter { it.requestedBy == s.userId || it.reportId in open }
                    .map { shown(s, it, withData = false) },
        )
    }

    /** The standard roles this user holds, themselves or through a clone; never empty, for SQL's `IN`. */
    private fun families(s: Session) = s.roles.map { customRoles.baseOf(s.tenant, it) }.ifEmpty { listOf("") }

    private fun reads(s: Session, id: String): Boolean =
        jdbc.sql("SELECT count(*) FROM report_run_readers WHERE run_id = :id AND role IN (:roles)")
            .param("id", id).param("roles", families(s)).query(Int::class.java).single() > 0

    fun get(s: Session, id: String): Map<String, Any?> = shown(s, own(s, id), withData = true)

    /**
     * A run's file exactly as stored; the policy is asked again, as roles may have changed since the
     * run. The CSV is made with the run; Excel and PDF, in English or Arabic, on the first download
     * and kept beside it with their own hash (ADR-0072).
     */
    fun file(s: Session, id: String, format: String?, language: String?): StoredFile {
        val run = own(s, id)
        val f = format ?: CSV
        val lang = language ?: "en"
        if (f !in FORMATS) bad("format is csv, xlsx or pdf")
        if (lang !in ReportLabels.LANGUAGES) bad("lang is en or ar")
        // BRD "Export data to file" and BR-11 (ADR-0080): the page shows a run; only an exporter takes the file.
        approvals.permitted(s)
        approvals.require(s, run.id, emptyMap(), run.rowCount)
        val file = stored(run, f, lang)
        audit.append(
            s.tenant,
            s.userId,
            s.roles,
            "report.download",
            "${run.reportId}:$id",
            "OK",
            change = Change(null, mapOf("format" to f)),
        )
        return file
    }

    /** The run's [format] file, made now if nobody asked for it before. */
    fun stored(run: Run, format: String, language: String): StoredFile {
        val name = "${run.reportId}_${run.requestedAt.toString().take(10)}_${run.id}"
        if (format == CSV) return StoredFile("$name.csv", "text/csv;charset=UTF-8", run.csv.toByteArray(), run.sha256)
        kept(run.id, format, language)?.let { (bytes, hash) ->
            return StoredFile("${name}_$language.$format", mediaType(format), bytes, hash)
        }
        if (format == PDF && run.rowCount > PdfFile.MAX_ROWS) {
            throw ApiProblem(
                HttpStatus.UNPROCESSABLE_ENTITY,
                "TOO_MANY_ROWS_FOR_PDF",
                "over ${PdfFile.MAX_ROWS} rows; take the Excel or CSV file",
            )
        }
        val data: Map<String, Any?> = mapper.readValue(run.data)
        val columns = (data["columns"] as List<*>).map { it as String }
        val rows = (data["rows"] as List<*>).map { r -> (r as List<*>).map { it as String? } }
        val doc = labels.document(run, mapper.readValue(run.params), columns, rows, language)
        val bytes = if (format == PDF) PdfFile.render(doc) else XlsxFile.render(doc)
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        jdbc.sql(
            """
            INSERT INTO report_files (run_id, format, language, sha256, content, created_at) VALUES (:id, :f, :l, :h, :c, :now)
            ON CONFLICT (run_id, format, language) DO NOTHING
            """.trimIndent(),
        ).param("id", run.id).param("f", format).param("l", language).param("h", hash).param("c", bytes)
            .param("now", Timestamp.from(clock.instant())).update()
        // Two first downloads at once: both serve the one that was kept.
        val (first, firstHash) = kept(run.id, format, language)!!
        return StoredFile("${name}_$language.$format", mediaType(format), first, firstHash)
    }

    private fun kept(id: String, format: String, language: String): Pair<ByteArray, String>? =
        jdbc.sql("SELECT content, sha256 FROM report_files WHERE run_id = :id AND format = :f AND language = :l")
            .param("id", id).param("f", format).param("l", language)
            .query { rs, _ -> rs.getBytes(1) to rs.getString(2) }.optional().orElse(null)

    private fun mediaType(format: String) = if (format == PDF) PdfFile.MEDIA_TYPE else XlsxFile.MEDIA_TYPE

    class StoredFile(val name: String, val mediaType: String, val bytes: ByteArray, val sha256: String)

    // ---- sources --------------------------------------------------------------------------------

    private fun fromGateway(def: ReportDef, params: Map<String, String>): Triple<List<String>, List<List<String?>>, String?> {
        val r = gateway.read("/reports/${def.id}", params.entries.map { it.key to it.value })
        if (r.status == 400) throw ApiProblem(HttpStatus.BAD_REQUEST, r.code ?: "INVALID_REQUEST", "the gateway refused the parameters")
        // The lakehouse reports before their first build, or where none is served (ADR-0039).
        if (r.status == 503 && r.code in setOf("REPORTS_NOT_BUILT", "LAKEHOUSE_NOT_CONFIGURED")) {
            throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "REPORT_NOT_READY", "this report has not been built yet")
        }
        if (r.status == null || r.status !in 200..299) {
            throw ApiProblem(HttpStatus.BAD_GATEWAY, "GATEWAY_UNAVAILABLE", "the gateway did not answer; try again")
        }
        val body = r.body.orEmpty()
        val columns = (body["columns"] as? List<*>)?.map { it as? String }
        if (columns != def.columns) throw ApiProblem(HttpStatus.BAD_GATEWAY, "UNEXPECTED_REPORT", "the report's columns changed")
        val rows =
            (body["rows"] as? List<*>).orEmpty().map { row ->
                val cells = row as? List<*>
                if (cells == null || cells.size != columns.size || cells.any { it != null && (it !is String || it.length > 80) }) {
                    throw ApiProblem(HttpStatus.BAD_GATEWAY, "UNEXPECTED_REPORT", "a row does not match the report's columns")
                }
                cells.map { it as String? }
            }
        val generatedAt = (body["generated_at"] as? String)?.takeIf { runCatching { Instant.parse(it) }.isSuccess }
        return Triple(def.columns, rows, generatedAt)
    }

    private fun fromBff(s: Session, def: ReportDef, params: Map<String, String>, now: Instant): Pair<List<String>, List<List<String?>>> {
        val zone = ZoneId.of(params.getValue("time_zone"))
        val start = Timestamp.from(LocalDate.parse(params["from"]).atStartOfDay(zone).toInstant())
        val end = Timestamp.from(LocalDate.parse(params["to"]).plusDays(1).atStartOfDay(zone).toInstant())
        val rows =
            when (def.id) {
                // RP-31: everyone who has signed in to this dashboard, with their roles at the last sign-in.
                "RP-31" ->
                    jdbc
                        .sql(
                            """
                            SELECT l.user_id, l.display_name, l.roles, l.created_at,
                                   (SELECT count(*) FROM sessions x WHERE x.tenant_id = :t AND x.user_id = l.user_id
                                      AND x.created_at >= :start AND x.created_at < :end) AS sign_ins,
                                   (SELECT count(*) FROM actions a WHERE a.tenant_id = :t AND a.action = 'change_user_roles'
                                      AND a.target = l.user_id AND a.status = 'DONE'
                                      AND a.updated_at >= :start AND a.updated_at < :end) AS role_changes
                            FROM (SELECT DISTINCT ON (user_id) user_id, display_name, roles, created_at FROM sessions
                                  WHERE tenant_id = :t ORDER BY user_id, created_at DESC) l
                            ORDER BY l.user_id
                            LIMIT $LIMIT
                            """.trimIndent(),
                        ).param("t", s.tenant)
                        .param("start", start)
                        .param("end", end)
                        .query { rs, _ ->
                            val last = rs.getTimestamp("created_at").toInstant()
                            listOf(
                                rs.getString("user_id"),
                                rs.getString("display_name"),
                                rs.getString("roles").replace(",", " "),
                                last.truncatedTo(ChronoUnit.SECONDS).toString(),
                                rs.getLong("sign_ins").toString(),
                                rs.getLong("role_changes").toString(),
                                if (last.isBefore(now.minus(DORMANT))) "yes" else "no",
                            )
                        }.list()
                // RP-32: the audit chain for the period, with each entry's hash so it can be checked.
                else ->
                    jdbc
                        .sql(
                            """
                            SELECT position, at, user_id, roles, event, object, outcome, unmasked, trace_id, hash,
                                   client_ip, change_values FROM audit_log
                            WHERE tenant_id = :t AND at >= :start AND at < :end ORDER BY position LIMIT $LIMIT
                            """.trimIndent(),
                        ).param("t", s.tenant)
                        .param("start", start)
                        .param("end", end)
                        .query { rs, _ ->
                            listOf(
                                rs.getLong("position").toString(),
                                rs.getTimestamp("at").toInstant().toString(),
                                rs.getString("user_id"),
                                rs.getString("roles").replace(",", " "),
                                rs.getString("event"),
                                rs.getString("object"),
                                rs.getString("outcome"),
                                if (rs.getBoolean("unmasked")) "yes" else "no",
                                rs.getString("trace_id"),
                                rs.getString("hash"),
                                rs.getString("client_ip"),
                                rs.getString("change_values"),
                            )
                        }.list()
            }
        return def.columns to rows
    }

    // ---- helpers --------------------------------------------------------------------------------

    data class Run(
        val id: String,
        val reportId: String,
        val params: String,
        val requestedBy: String,
        val requestedName: String?,
        val requestedAt: Instant,
        val rowCount: Int,
        val data: String,
        val csv: String,
        val sha256: String,
        val regulatory: Boolean,
        val keepUntil: Instant,
    )

    private fun Run.view(withData: Boolean): Map<String, Any?> {
        val p: Map<String, Any?> = mapper.readValue(params)
        return mapOf(
            "id" to id,
            "report_id" to reportId,
            "from" to p["from"],
            "to" to p["to"],
            "time_zone" to p["time_zone"],
            "merchant_id" to p["merchant_id"],
            "custom_name" to p["custom_name"],
            "requested_by" to requestedBy,
            "requested_name" to requestedName,
            "requested_at" to requestedAt.toString(),
            "row_count" to rowCount,
            "sha256" to sha256,
            "regulatory" to regulatory,
            "keep_until" to keepUntil.toString(),
            "watermark" to watermark(requestedName, requestedBy, requestedAt),
        ) + (if (withData) mapper.readValue<Map<String, Any?>>(data) else emptyMap())
    }

    private fun own(s: Session, id: String): Run {
        if (!RUN_ID.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such run")
        val run =
            find(s, id)?.takeIf { it.requestedBy == s.userId || reads(s, id) }
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such run")
        permitted(s, CATALOGUE.first { it.id == run.reportId })
        return run
    }

    private fun find(s: Session, id: String): Run? = byId(s.tenant, id)

    fun byId(tenant: String, id: String): Run? = jdbc
        .sql("$SELECT WHERE id = :id AND tenant_id = :t")
        .param("id", id)
        .param("t", tenant)
        .query { rs, _ -> row(rs) }
        .optional()
        .orElse(null)

    private fun row(rs: java.sql.ResultSet) = Run(
        id = rs.getString("id"),
        reportId = rs.getString("report_id"),
        params = rs.getString("params"),
        requestedBy = rs.getString("requested_by"),
        requestedName = rs.getString("requested_name"),
        requestedAt = rs.getTimestamp("requested_at").toInstant(),
        rowCount = rs.getInt("row_count"),
        data = rs.getString("data"),
        csv = rs.getString("file_csv"),
        sha256 = rs.getString("sha256"),
        regulatory = rs.getBoolean("regulatory"),
        keepUntil = rs.getTimestamp("keep_until").toInstant(),
    )

    private fun permitted(s: Session, def: ReportDef) {
        val d = policy.view(customRoles.user(s), def.permission)
        if (!d.allow) {
            val status = if (d.reason == "POLICY_UNAVAILABLE") HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.FORBIDDEN
            throw ApiProblem(status, d.reason ?: "NOT_PERMITTED", "Not permitted")
        }
    }

    private fun watermark(s: Session, at: Instant) = watermark(s.displayName, s.userId, at)

    companion object {
        const val MAX_ROWS = 100_000
        const val CSV = "csv"
        const val PDF = "pdf"
        val FORMATS = setOf(CSV, "xlsx", PDF)
        private const val LIMIT = MAX_ROWS + 1
        private val DORMANT = Duration.ofDays(90)
        private val RUN_ID = Regex("^rpr_[0-9a-f]{24}$")
        private val MERCHANT = Regex("^mer_[0-9A-Za-z]{1,40}$")
        private const val SELECT =
            "SELECT id, report_id, params, requested_by, requested_name, requested_at, row_count, data, file_csv, sha256, regulatory, " +
                "keep_until FROM report_runs"

        private fun gw(vararg columns: String) = columns.toList()

        /** The BRD's 32 reports in its seven groups. The ones with a source can be run now. */
        val CATALOGUE: List<ReportDef> =
            listOf(
                ReportDef(
                    "RP-01",
                    "payments",
                    "reports.run",
                    "gateway",
                    gw("date", "funding_source", "currency", "payments", "credited", "failed", "in_progress", "success_rate") +
                        "credited_value",
                ),
                ReportDef(
                    "RP-02",
                    "payments",
                    "reports.run",
                    "gateway",
                    gw("date", "hour", "payments", "peak_minute", "peak_minute_payments", "capacity_used"),
                ),
                ReportDef(
                    "RP-03",
                    "payments",
                    "reports.run",
                    "gateway",
                    gw("status", "reason_code", "station", "payments", "share_of_all"),
                ),
                ReportDef(
                    "RP-04",
                    "payments",
                    "reports.run",
                    "gateway",
                    gw("date", "station", "payments", "p50_ms", "p95_ms", "over_10s"),
                ),
                ReportDef("RP-05", "payments", "reports.run", "gateway", gw("type", "age_band", "open", "past_due", "oldest_raised_at")),
            ) +
                listOf(
                    // RP-02, 06, 07 and 25 from the transaction engine (ADR-0050).
                    ReportDef(
                        "RP-06",
                        "payments",
                        "reports.run",
                        "gateway",
                        gw("resolver", "type", "closed", "resolved", "written_off", "within_service_level", "outside_service_level"),
                    ),
                    ReportDef(
                        "RP-07",
                        "payments",
                        "reports.run",
                        "gateway",
                        gw("month", "channel", "funding_source", "currency", "payments", "share_of_month", "credited_value"),
                    ),
                    // RP-08 and RP-19 from the lakehouse, served by the reconciliation service (ADR-0050).
                    ReportDef(
                        "RP-08",
                        "payments",
                        "reports.run",
                        "gateway",
                        gw("statement_month", "merchant_id", "currency", "payments", "payment_value") +
                            gw("refunds", "refund_value", "fees", "net", "disputes"),
                    ),
                ) +
                // RP-09 to RP-11 and RP-13 from the risk engine (ADR-0050).
                listOf(
                    ReportDef(
                        "RP-09",
                        "face",
                        "reports.run",
                        "gateway",
                        gw("date", "checks", "passed", "step_up", "failed", "blocked", "pass_rate", "step_up_rate", "fail_rate") +
                            gw("failed_capture", "failed_geometry", "failed_rppg", "failed_deepfake", "failed_match", "failed_signing"),
                    ),
                    ReportDef("RP-10", "face", "reports.run", "gateway", gw("date", "fraud_type", "device_model", "attempts")),
                    ReportDef(
                        "RP-11",
                        "face",
                        "reports.run",
                        "gateway",
                        gw("device_model", "os_version", "sdk_version", "checks", "failed", "fail_rate", "fraud_attempts"),
                    ),
                    // RP-12 from the FPID vault (ADR-0050).
                    ReportDef(
                        "RP-12",
                        "face",
                        "reports.run",
                        "gateway",
                        gw("week_starting", "new_fpids", "idplus_linked", "idplus_not_linked", "devices_added") +
                            gw("reenrolments_requested", "devices_reenrolled"),
                    ),
                ) +
                listOf(
                    ReportDef("RP-13", "fraud", "reports.run", "gateway", gw("month", "score", "bucket_from", "bucket_to", "count")),
                    ReportDef(
                        "RP-14",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw("priority", "type", "alert_status", "age_band", "alerts", "past_resolution_due"),
                    ),
                    ReportDef(
                        "RP-15",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw("case_id", "case_status", "closure_reason", "payments", "currency", "payment_value", "fpids", "devices") +
                            gw("merchants", "created_at", "closed_at", "referred_at"),
                    ),
                    ReportDef(
                        "RP-16",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw("month", "currency", "confirmed_payments", "confirmed_value", "saved_payments", "value_saved", "value_lost"),
                    ),
                    ReportDef("RP-17", "fraud", "reports.run", "gateway", gw("source", "reason_code", "stepped_up", "held", "declined")),
                    ReportDef(
                        "RP-18",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw("entry_kind", "entry", "hits", "added_at", "added_by", "expires_at", "removed_at"),
                    ),
                    ReportDef(
                        "RP-19",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw("statement_month", "merchant_id", "currency", "payments", "refunds", "refund_rate", "risk_level") +
                            gw("disputes", "dispute_rate"),
                    ),
                    ReportDef(
                        "RP-20",
                        "fraud",
                        "reports.run",
                        "gateway",
                        gw(
                            "proposal_id",
                            "rule_id",
                            "proposed_value",
                            "currency",
                            "proposal_status",
                            "proposed_by",
                            "approved_by",
                            "created_at",
                        ),
                    ),
                ) +
                // RP-21 to RP-24 from the lakehouse, served by the reconciliation service (ADR-0039).
                listOf(
                    ReportDef(
                        "RP-21",
                        "money",
                        "reports.run",
                        "gateway",
                        gw("business_date", "rail", "run_id", "attempt", "status", "facepal_records") +
                            gw("matched", "breaks", "carried", "error") +
                            gw("missing_in_iburaq", "missing_in_facepal", "missing_in_bank", "missing_in_acquirer", "amount_differs"),
                    ),
                    ReportDef(
                        "RP-22",
                        "money",
                        "reports.run",
                        "gateway",
                        gw("business_date", "run_id", "break_id", "end_to_end_id", "payment_id", "kind", "amount", "currency") +
                            gw("exception_id", "exception_status", "owner", "age_days"),
                    ),
                    ReportDef(
                        "RP-23",
                        "money",
                        "reports.run",
                        "gateway",
                        gw("billing_month", "merchant_id", "currency", "payments", "payment_value", "fees", "fee_differences"),
                    ),
                    ReportDef(
                        "RP-24",
                        "money",
                        "reports.run",
                        "gateway",
                        gw("billing_month", "currency", "payments", "payment_value", "fees", "revenue_share", "facepal_net"),
                    ),
                    ReportDef(
                        "RP-25",
                        "money",
                        "reports.run",
                        "gateway",
                        gw(
                            "request_type",
                            "request_status",
                            "currency",
                            "requests",
                            "approved_by_checker",
                            "amount_requested",
                            "amount_returned",
                        ),
                    ),
                ) +
                listOf("RP-26", "RP-27").map { ReportDef(it, "regulatory", "reports.regulatory", null) } +
                // RP-28 from the risk engine, which keeps the limits each assessment applied (ADR-0050).
                listOf(
                    ReportDef(
                        "RP-28",
                        "regulatory",
                        "reports.regulatory",
                        "gateway",
                        gw("month", "currency", "payments_checked", "declined_per_payment", "declined_daily") +
                            gw("declined_customer_per_payment", "declined_customer_daily", "breaches", "limits_not_recorded"),
                    ),
                ) +
                listOf(
                    // RP-29 from the transaction engine, which keeps the disputes (ADR-0063).
                    ReportDef(
                        "RP-29",
                        "regulatory",
                        "reports.run",
                        "gateway",
                        gw("kind", "channel", "outcome", "disputes", "closed", "closed_in_time", "median_hours_to_close"),
                    ),
                    ReportDef(
                        "RP-30",
                        "platform",
                        "reports.run",
                        "gateway",
                        gw("service", "incidents", "open_now", "minutes_affected", "availability"),
                    ),
                    ReportDef(
                        "RP-31",
                        "access",
                        "admin.users_roles",
                        "bff",
                        gw("user_id", "display_name", "roles", "last_sign_in", "sign_ins", "role_changes", "dormant"),
                    ),
                    ReportDef(
                        "RP-32",
                        "access",
                        "admin.audit_log",
                        "bff",
                        gw(
                            "position", "at", "user_id", "roles", "event", "object", "outcome", "unmasked", "trace_id", "hash",
                            "client_ip", "change",
                        ),
                    ),
                )

        fun watermark(name: String?, userId: String, at: Instant) =
            "Requested by ${name ?: userId} ($userId) at $at. Confidential: for the bank's staff only."

        /** The validated parameters, in a fixed order, with the time zone filled in. */
        fun params(req: RunRequest, bankZone: ZoneId): Map<String, String> {
            val zone = req.timeZone ?: bankZone.id
            try {
                ZoneId.of(zone)
            } catch (e: DateTimeException) {
                bad("unknown time zone")
            }
            val (from, to) =
                try {
                    LocalDate.parse(req.from) to LocalDate.parse(req.to)
                } catch (e: DateTimeParseException) {
                    bad("from and to are dates like 2026-12-01")
                }
            if (to.isBefore(from) || ChronoUnit.DAYS.between(from, to) > 400) bad("to is on or after from, and at most 400 days later")
            if (req.merchantId != null && !MERCHANT.matches(req.merchantId)) bad("merchant_id is mer_ and letters or digits")
            return linkedMapOf("from" to req.from, "to" to req.to, "time_zone" to zone) +
                (req.merchantId?.let { mapOf("merchant_id" to it) } ?: emptyMap())
        }

        /**
         * RFC 4180 CSV in UTF-8 with a byte-order mark (so spreadsheet programs read Arabic names), the
         * watermark as the first and last lines (RP-F3). A cell that a spreadsheet would run as a
         * formula is prefixed with an apostrophe.
         */
        fun csv(title: String, watermark: String, columns: List<String>, rows: List<List<String?>>): String {
            val b = StringBuilder("")
            fun line(cells: List<String?>) = cells.joinToString(",") { cell(it) }.also { b.append(it).append("\r\n") }
            line(listOf(title))
            line(listOf(watermark))
            line(columns)
            rows.forEach { line(it) }
            line(listOf(watermark))
            return b.toString()
        }

        private fun cell(v: String?): String {
            if (v == null) return ""
            val safe = if (v.isNotEmpty() && v[0] in "=+-@\t\r") "'$v" else v
            return if (safe.any { it in ",\"\r\n" }) "\"" + safe.replace("\"", "\"\"") + "\"" else safe
        }

        private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
    }
}
