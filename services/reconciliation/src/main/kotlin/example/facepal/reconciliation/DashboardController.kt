package example.facepal.reconciliation

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 `listReconciliationRuns` and `listReconciliationBreaks` (ADR-0037), reached only
 * through gateway-api, which has checked that the caller is the bank's dashboard. The bank is
 * X-FacePal-Tenant; the answers are the operators' pages, cut to the bank.
 */
@RestController
@RequestMapping("/internal/gateway/v1/reconciliation")
class DashboardController(private val reads: ReconciliationController) {
    @GetMapping("/runs")
    fun runs(
        @RequestHeader(ReconciliationController.TENANT) tenant: String,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = reads.listRuns(tenant, limit, cursor)

    @GetMapping("/breaks")
    fun breaks(
        @RequestHeader(ReconciliationController.TENANT) tenant: String,
        @RequestParam(name = "run_id", required = false) runId: String?,
        @RequestParam(defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = reads.listBreaks(tenant, runId, limit, cursor)
}
