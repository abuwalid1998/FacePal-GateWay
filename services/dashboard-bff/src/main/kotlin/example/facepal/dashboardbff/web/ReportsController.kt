package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.reports.Reports
import example.facepal.dashboardbff.reports.RunRequest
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
import org.springframework.web.bind.annotation.RestController

/** Reports (ADR-0030): the catalogue, runs, the user's history and the stored files. */
@RestController
class ReportsController(private val reports: Reports) {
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

    /** The CSV exactly as stored; `X-Content-SHA256` is the hash kept with it (RP-F4). */
    @GetMapping("/api/reports/runs/{id}/file")
    fun file(request: HttpServletRequest, @PathVariable id: String): ResponseEntity<ByteArray> {
        val (csv, run) = reports.file(SessionInterceptor.session(request), id)
        val name = "${run.reportId}_${run.requestedAt.toString().take(10)}_${run.id}.csv"
        return ResponseEntity
            .ok()
            .contentType(MediaType.parseMediaType("text/csv;charset=UTF-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
            .header("X-Content-SHA256", run.sha256)
            .header(HttpHeaders.CACHE_CONTROL, "no-store")
            .body(csv.toByteArray(Charsets.UTF_8))
    }
}
