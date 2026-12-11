package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.reads.Reads
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController

/** What `web/dashboard` reads (ADR-0027); each call is decided by the policy in [Reads]. */
@RestController
class ReadsController(private val reads: Reads) {
    @GetMapping("/api/stats")
    fun stats(request: HttpServletRequest): Map<String, Any?> = reads.stats(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/payments")
    fun search(request: HttpServletRequest): Map<String, Any?> = reads.search(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/payments/{id}")
    fun detail(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        reads.detail(SessionInterceptor.session(request), id)

    @GetMapping("/api/payments/{id}/journey")
    fun journey(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        reads.journey(SessionInterceptor.session(request), id, query(request))

    /** The first value of each parameter; [Reads] keeps only the ones it knows. */
    private fun query(request: HttpServletRequest): Map<String, String?> = request.parameterMap.mapValues { it.value.firstOrNull() }
}
