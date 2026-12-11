package example.facepal.transactionengine.api

import example.facepal.transactionengine.api.PaymentController.Companion.TENANT
import example.facepal.transactionengine.gateway.GatewayReads
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 reads owned by the engine (ADR-0027), reached only through gateway-api, which has
 * checked that the caller is the bank's dashboard (ADR-0026). The bank is X-FacePal-Tenant.
 */
@RestController
@RequestMapping("/internal/gateway/v1")
class GatewayController(private val reads: GatewayReads) {
    @GetMapping("/payments")
    fun searchPayments(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
        @RequestParam(name = "amount_min", required = false) amountMin: String?,
        @RequestParam(name = "amount_max", required = false) amountMax: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = reads.search(
        tenant,
        GatewayReads.Search(
            q = q,
            statuses = status?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty(),
            merchantId = merchantId,
            amountMin = amountMin,
            amountMax = amountMax,
            from = from,
            to = to,
            limit = limit,
            cursor = cursor,
        ),
    )

    @GetMapping("/payments/{id}")
    fun getPaymentDetail(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> = reads.detail(tenant, id)

    @GetMapping("/payments/{id}/journey")
    fun getPaymentJourney(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestParam(required = false, defaultValue = "500") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = reads.journey(tenant, id, limit, cursor)

    @GetMapping("/stats")
    fun getStats(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false, defaultValue = "today") period: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(name = "time_zone", required = false, defaultValue = "Asia/Hebron") timeZone: String,
    ): Map<String, Any?> = reads.stats(tenant, period, from, to, timeZone)
}
