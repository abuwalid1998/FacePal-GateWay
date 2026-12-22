package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.reports.CustomReport
import example.facepal.dashboardbff.reports.CustomReports
import example.facepal.dashboardbff.reports.CustomRequest
import example.facepal.dashboardbff.reports.Reports
import example.facepal.dashboardbff.reports.RunRequest
import example.facepal.dashboardbff.reports.ScheduleRequest
import example.facepal.dashboardbff.reports.Schedules
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** Reports (ADR-0030): the catalogue, runs, the user's history and the stored files. */
@RestController
class ReportsController(private val reports: Reports, private val custom: CustomReports, private val schedules: Schedules) {
    @GetMapping("/api/reports")
    fun catalogue(request: HttpServletRequest): Map<String, Any?> = reports.catalogue(SessionInterceptor.session(request))

    @PostMapping("/api/reports/runs")
    fun run(
        request: HttpServletRequest,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: RunRequest,
    ): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(HttpStatus.CREATED).body(reports.run(SessionInterceptor.session(request), key, body))

    @GetMapping("/api/reports/runs")
    fun history(request: HttpServletRequest): Map<String, Any?> = reports.history(SessionInterceptor.session(request))

    @GetMapping("/api/reports/runs/{id}")
    fun get(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> = reports.get(SessionInterceptor.session(request), id)

    /** RP-F6 (ADR-0073): the user's own saved reports, made from catalogue reports they may run. */
    @GetMapping("/api/reports/custom")
    fun customReports(request: HttpServletRequest): Map<String, Any?> = mapOf("items" to custom.list(SessionInterceptor.session(request)))

    @PostMapping("/api/reports/custom")
    fun saveCustom(
        request: HttpServletRequest,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: CustomRequest,
    ): ResponseEntity<CustomReport> {
        val s = SessionInterceptor.session(request)
        return ResponseEntity.status(HttpStatus.CREATED).body(custom.create(s, key, reports.runnable(s, body.reportId), body))
    }

    /** Deleting twice is a 404 the second time; the header is asked for like on every write. */
    @PostMapping("/api/reports/custom/{id}/delete")
    fun deleteCustom(
        request: HttpServletRequest,
        @Suppress("UNUSED_PARAMETER") @RequestHeader("Idempotency-Key") key: String,
        @PathVariable id: String,
    ): ResponseEntity<Void> {
        custom.delete(SessionInterceptor.session(request), id)
        return ResponseEntity.noContent().build()
    }

    /** RP-F2 (ADR-0074): the user's own schedules, and what the form for a new one may offer. */
    @GetMapping("/api/reports/schedules")
    fun scheduled(request: HttpServletRequest): Map<String, Any?> = schedules.list(SessionInterceptor.session(request))

    @GetMapping("/api/reports/schedules/options")
    fun scheduleOptions(request: HttpServletRequest, @RequestParam("report_id") reportId: String): Map<String, Any?> =
        schedules.options(SessionInterceptor.session(request), reportId)

    @PostMapping("/api/reports/schedules")
    fun schedule(
        request: HttpServletRequest,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody body: ScheduleRequest,
    ): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(HttpStatus.CREATED).body(schedules.create(SessionInterceptor.session(request), key, body))

    @PostMapping("/api/reports/schedules/{id}/delete")
    fun deleteSchedule(
        request: HttpServletRequest,
        @Suppress("UNUSED_PARAMETER") @RequestHeader("Idempotency-Key") key: String,
        @PathVariable id: String,
    ): ResponseEntity<Void> {
        schedules.delete(SessionInterceptor.session(request), id)
        return ResponseEntity.noContent().build()
    }

    /** The file exactly as stored (`format` csv, xlsx or pdf; `lang` en or ar); `X-Content-SHA256` is its hash (RP-F4). */
    @GetMapping("/api/reports/runs/{id}/file")
    fun file(
        request: HttpServletRequest,
        @PathVariable id: String,
        @RequestParam(required = false) format: String?,
        @RequestParam(required = false) lang: String?,
    ): ResponseEntity<ByteArray> {
        val file = reports.file(SessionInterceptor.session(request), id, format, lang)
        return download(file)
    }
}

/** A file made here: never cached, never shown in the page, with its own hash. */
internal fun download(file: Reports.StoredFile): ResponseEntity<ByteArray> = ResponseEntity
    .ok()
    .contentType(MediaType.parseMediaType(file.mediaType))
    .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.name).build().toString())
    .header("X-Content-SHA256", file.sha256)
    .header(HttpHeaders.CACHE_CONTROL, "no-store")
    .body(file.bytes)
