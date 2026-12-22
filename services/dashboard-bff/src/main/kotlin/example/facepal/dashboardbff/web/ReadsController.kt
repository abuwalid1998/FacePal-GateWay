package example.facepal.dashboardbff.web

import example.facepal.dashboardbff.reads.CustomerReads
import example.facepal.dashboardbff.reads.Events
import example.facepal.dashboardbff.reads.FraudReads
import example.facepal.dashboardbff.reads.MerchantReads
import example.facepal.dashboardbff.reads.ProofReads
import example.facepal.dashboardbff.reads.Reads
import example.facepal.dashboardbff.reports.PaymentExport
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

/** What `web/dashboard` reads (ADR-0027); each call is decided by the policy in [Reads]. */
@RestController
class ReadsController(
    private val reads: Reads,
    private val events: Events,
    private val fraud: FraudReads,
    private val customers: CustomerReads,
    private val merchants: MerchantReads,
    private val proof: ProofReads,
    private val export: PaymentExport,
) {
    @GetMapping("/api/stats")
    fun stats(request: HttpServletRequest): Map<String, Any?> = reads.stats(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/payments")
    fun search(request: HttpServletRequest): Map<String, Any?> = reads.search(SessionInterceptor.session(request), query(request))

    /** TX-08 (ADR-0080): the same list as a file. */
    @GetMapping("/api/payments/export")
    fun export(request: HttpServletRequest): ResponseEntity<ByteArray> =
        download(export.file(SessionInterceptor.session(request), query(request)))

    @GetMapping("/api/payments/{id}")
    fun detail(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        reads.detail(SessionInterceptor.session(request), id)

    @GetMapping("/api/payments/{id}/journey")
    fun journey(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        reads.journey(SessionInterceptor.session(request), id, query(request))

    /** TX-05 (ADR-0075) and TX-06 (ADR-0076): fetched when someone opens the panel. */
    @GetMapping("/api/payments/{id}/messages")
    fun messages(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        proof.messages(SessionInterceptor.session(request), id)

    @GetMapping("/api/payments/{id}/evidence")
    fun evidence(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        proof.evidence(SessionInterceptor.session(request), id)

    @GetMapping("/api/exceptions")
    fun exceptions(request: HttpServletRequest): Map<String, Any?> = reads.exceptions(SessionInterceptor.session(request), query(request))

    /** ADR-0037: reconciliation runs and one run's breaks. */
    @GetMapping("/api/reconciliation/runs")
    fun reconciliationRuns(request: HttpServletRequest): Map<String, Any?> =
        reads.reconciliationRuns(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/reconciliation/breaks")
    fun reconciliationBreaks(request: HttpServletRequest): Map<String, Any?> =
        reads.reconciliationBreaks(SessionInterceptor.session(request), query(request))

    /** FC-01 to FC-04 (ADR-0040): the bank's face checks, one check, and the counts. */
    @GetMapping("/api/face-checks")
    fun faceChecks(request: HttpServletRequest): Map<String, Any?> = reads.faceChecks(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/face-checks/stats")
    fun faceCheckStats(request: HttpServletRequest): Map<String, Any?> =
        reads.faceCheckStats(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/face-checks/{id}")
    fun faceCheck(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        reads.faceCheck(SessionInterceptor.session(request), id)

    /** FD-01 to FD-10 (ADR-0041): the Fraud centre. */
    @GetMapping("/api/payments/{id}/risk")
    fun risk(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> = fraud.risk(SessionInterceptor.session(request), id)

    @GetMapping("/api/fraud/alerts")
    fun alerts(request: HttpServletRequest): Map<String, Any?> = fraud.alerts(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/fraud/holds")
    fun holds(request: HttpServletRequest): Map<String, Any?> = fraud.holds(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/fraud/cases")
    fun cases(request: HttpServletRequest): Map<String, Any?> = fraud.cases(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/fraud/cases/{id}")
    fun case(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> = fraud.case(SessionInterceptor.session(request), id)

    @GetMapping("/api/fraud/watchlists")
    fun watchlists(request: HttpServletRequest): Map<String, Any?> = fraud.watchlists(SessionInterceptor.session(request))

    @GetMapping("/api/fraud/rules")
    fun rules(request: HttpServletRequest): Map<String, Any?> = fraud.rules(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/fraud/stats")
    fun fraudStats(request: HttpServletRequest): Map<String, Any?> = fraud.stats(SessionInterceptor.session(request), query(request))

    /** CU-01 to CU-05 (ADR-0043): a customer by FPID, or by one of their payments for a masked reader. */
    @GetMapping("/api/customers/{ref}")
    fun customer(request: HttpServletRequest, @PathVariable ref: String): Map<String, Any?> =
        customers.profile(SessionInterceptor.session(request), ref)

    @GetMapping("/api/customers/{ref}/payments")
    fun customerPayments(request: HttpServletRequest, @PathVariable ref: String): Map<String, Any?> =
        customers.payments(SessionInterceptor.session(request), ref, query(request))

    @GetMapping("/api/customers/{ref}/face-checks")
    fun customerFaceChecks(request: HttpServletRequest, @PathVariable ref: String): Map<String, Any?> =
        customers.faceChecks(SessionInterceptor.session(request), ref, query(request))

    /** ME-01 to ME-03 (ADR-0044): the bank's merchants with the month's figures from the lakehouse. */
    @GetMapping("/api/merchants")
    fun merchants(request: HttpServletRequest): Map<String, Any?> = merchants.list(SessionInterceptor.session(request), query(request))

    @GetMapping("/api/merchants/{id}")
    fun merchant(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        merchants.detail(SessionInterceptor.session(request), id, query(request))

    @GetMapping("/api/merchants/{id}/payments")
    fun merchantPayments(request: HttpServletRequest, @PathVariable id: String): Map<String, Any?> =
        merchants.payments(SessionInterceptor.session(request), id, query(request))

    /** IN-01: the status page and every user's health strip (ADR-0029). */
    @GetMapping("/api/integrations/status")
    fun integrations(request: HttpServletRequest): Map<String, Any?> = reads.integrations(SessionInterceptor.session(request))

    @GetMapping("/api/integrations/settings/{service}")
    fun integrationSettings(request: HttpServletRequest, @PathVariable service: String): Map<String, Any?> =
        reads.integrationSettings(SessionInterceptor.session(request), service)

    @GetMapping("/api/integrations/settings/{service}/history")
    fun integrationSettingsHistory(request: HttpServletRequest, @PathVariable service: String): Map<String, Any?> =
        reads.integrationSettingsHistory(SessionInterceptor.session(request), service, query(request))

    /** IN-04's test button: a heartbeat now, which changes nothing. */
    @GetMapping("/api/integrations/settings/{service}/connection")
    fun integrationConnection(request: HttpServletRequest, @PathVariable service: String): Map<String, Any?> =
        reads.integrationConnection(SessionInterceptor.session(request), service)

    @GetMapping("/api/integrations/sdk")
    fun sdkSettings(request: HttpServletRequest): Map<String, Any?> = reads.sdkSettings(SessionInterceptor.session(request))

    /** IN-05 (ADR-0061): the rollout's history, page by page. */
    @GetMapping("/api/integrations/sdk/devices")
    fun sdkDevices(request: HttpServletRequest): Map<String, Any?> = reads.sdkDevices(SessionInterceptor.session(request))

    @GetMapping("/api/integrations/sdk/history")
    fun sdkHistory(request: HttpServletRequest): Map<String, Any?> = reads.sdkHistory(SessionInterceptor.session(request), query(request))

    /** LM-01: the live stream (Server-Sent Events); the browser reconnects with Last-Event-ID. */
    @GetMapping("/api/events")
    fun events(
        request: HttpServletRequest,
        @RequestHeader(name = "Last-Event-ID", required = false) lastEventId: String?,
    ): ResponseEntity<StreamingResponseBody> {
        val upstream = events.open(SessionInterceptor.session(request), lastEventId)
        return ResponseEntity
            .ok()
            .contentType(MediaType.TEXT_EVENT_STREAM)
            .header("Cache-Control", "no-store")
            .header("X-Accel-Buffering", "no")
            .body(StreamingResponseBody { out -> events.relay(upstream, out) })
    }

    /** The first value of each parameter; [Reads] keeps only the ones it knows. */
    private fun query(request: HttpServletRequest): Map<String, String?> = request.parameterMap.mapValues { it.value.firstOrNull() }
}
