package example.facepal.transactionengine.api

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.api.PaymentController.Companion.TENANT
import example.facepal.transactionengine.exceptions.DisputeOpen
import example.facepal.transactionengine.exceptions.ExceptionFixRequest
import example.facepal.transactionengine.exceptions.ExceptionUpdate
import example.facepal.transactionengine.exceptions.Exceptions
import example.facepal.transactionengine.exceptions.Signer
import example.facepal.transactionengine.gateway.GatewayReads
import example.facepal.transactionengine.gateway.MessageTrail
import example.facepal.transactionengine.gateway.PaymentEvidence
import example.facepal.transactionengine.integrations.IntegrationMonitor
import example.facepal.transactionengine.integrations.IntegrationSettings
import example.facepal.transactionengine.payments.HoldDecision
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.refunds.RefundRequest
import example.facepal.transactionengine.refunds.Refunds
import example.facepal.transactionengine.reports.Reports
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 operations owned by the engine (ADR-0027, ADR-0028), reached only through
 * gateway-api, which has checked that the caller is the bank's dashboard and verified the acting
 * user and checker (ADR-0026). The bank is X-FacePal-Tenant.
 */
@RestController
@RequestMapping("/internal/gateway/v1")
class GatewayController(
    private val reads: GatewayReads,
    private val exceptions: Exceptions,
    private val integrations: IntegrationMonitor,
    private val settings: IntegrationSettings,
    private val reports: Reports,
    private val payments: Payments,
    private val refunds: Refunds,
    private val recalls: Recalls,
    private val trail: MessageTrail,
    private val evidence: PaymentEvidence,
    mapper: ObjectMapper,
) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    /** gateway-v1 `listHeldPayments` (FD-03, ADR-0041): the bank's held payments, ending soonest first. */
    @GetMapping("/fraud/holds")
    fun listHeldPayments(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = reads.held(tenant, limit, cursor)

    /**
     * gateway-v1 `decideHold` (FD-03): release or decline, by the signed acting user. The note
     * stays with the bank's case tool. Answers the payment as the dashboard reads it.
     */
    @PostMapping("/fraud/holds/{id}/decision")
    fun decideHold(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        actor(actorSub, actorBase)
        val decision = try {
            strict.readValue<HoldDecision>(raw)
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        val answer = payments.decideHold(id, tenant, decision, key(key), IdempotentResponses.fingerprint("hold", raw))
        if (answer.status >= 400) {
            return ResponseEntity.status(answer.status).contentType(MediaType.APPLICATION_PROBLEM_JSON).body(answer.body)
        }
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(strict.writeValueAsString(reads.detail(tenant, id)))
    }

    /** gateway-v1 `sendStatusInquiry` (RS-04, ADR-0047): a pacs.028 a person asks for; no checker. */
    @PostMapping("/payments/{id}/inquiries")
    fun sendStatusInquiry(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
    ): ResponseEntity<String> {
        actor(actorSub, actorBase)
        return stored(payments.manualInquiry(id, tenant, key(key)))
    }

    /**
     * gateway-v1 `createRefundForPayment` (RS-07, ADR-0047): the payment's merchant refunds it
     * through its bank, exactly as a refund the merchant asks for (ADR-0017). The note stays in
     * the BFF's audit log.
     */
    @PostMapping("/refunds")
    fun createRefundForPayment(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checkerSub: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        actor(actorSub, actorBase)
        checkerSub ?: throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "a refund needs a second person")
        val idem = key(key)
        val body = try {
            // Money is a decimal string: a JSON number is refused, never coerced.
            require(strict.readTree(raw).path("amount").isTextual)
            strict.readValue<DashboardRefund>(raw)
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        val p = payments.load(body.paymentId, lock = false)?.takeIf { it.tenantId == tenant }
            ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment")
        val request = RefundRequest(p.id, p.merchantId, p.merchantTenantId, body.amount, body.currency)
        // Its own key space: a merchant's Idempotency-Key never meets the dashboard's.
        return stored(
            refunds.create(
                request,
                "dashboard:$tenant:$idem",
                IdempotentResponses.fingerprint("dashboard-refund", raw),
                checker = checkerSub,
            ),
        )
    }

    /**
     * gateway-v1 `requestRecall` (RS-06, ADR-0047): a camt.056 through the payer's bank, within 3
     * days of crediting. The note stays in the BFF's audit log; maker and checker are kept.
     */
    @PostMapping("/payments/{id}/recalls")
    fun requestRecall(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checkerSub: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val maker = actor(actorSub, actorBase)
        val checker = checker(maker, checkerSub, checkerBase)
        val idem = key(key)
        val body = try {
            strict.readValue<DashboardRecall>(raw)
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        if ((body.note?.length ?: 0) > 500) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "note is at most 500 characters")
        val fingerprint = IdempotentResponses.fingerprint("recall", id, raw)
        return stored(recalls.request(id, tenant, body.reasonCode, maker.sub, checker.sub, idem, fingerprint))
    }

    /**
     * gateway-v1 `retryTechnicalReject` (EX-02, ADR-0047): a technical reject sent again, once,
     * within 30 minutes. Answers the payment as the dashboard reads it.
     */
    @PostMapping("/payments/{id}/retries")
    fun retryTechnicalReject(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checkerSub: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
        @RequestBody(required = false) raw: String?,
    ): ResponseEntity<String> {
        val maker = actor(actorSub, actorBase)
        val checker = checker(maker, checkerSub, checkerBase)
        val idem = key(key)
        val body = raw?.takeIf { it.isNotBlank() } ?: "{}"
        val note = try {
            strict.readValue<DashboardRetry>(body).note
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        if ((note?.length ?: 0) > 500) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "note is at most 500 characters")
        val answer = payments.retry(id, tenant, maker, checker, idem, IdempotentResponses.fingerprint("retry", id, body))
        if (answer.status >= 400) return stored(answer)
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(strict.writeValueAsString(reads.detail(tenant, id)))
    }

    /** Maker-checker (BR-09): a second, different person, as gateway-api verified them. */
    private fun checker(maker: Signer, sub: String?, base: String?): Signer {
        sub ?: throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "this action needs a second person")
        if (sub == maker.sub) throw ApiProblem(HttpStatus.FORBIDDEN, "SAME_PERSON", "the checker cannot be the maker (BR-09)")
        return Signer(sub, base)
    }

    /** gateway-v1 `getRecall`: the recall and its camt.029 answer. */
    @GetMapping("/recalls/{id}")
    fun getRecall(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> = recalls.get(id, tenant)

    private fun stored(answer: StoredResponse): ResponseEntity<String> = ResponseEntity
        .status(answer.status)
        .contentType(if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON)
        .body(answer.body)

    /** gateway-v1 `getReportData` (RP-F1, ADR-0030): aggregates for the payer's bank, never a customer field. */
    @GetMapping("/reports/{reportId}")
    fun reportData(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable reportId: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(name = "time_zone", required = false, defaultValue = "Asia/Hebron") timeZone: String,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
    ): Map<String, Any?> = reports.run(tenant, reportId, from, to, timeZone, merchantId)

    /** gateway-v1 `getIntegrationStatus` (IN-01, ADR-0029): iBURAQ and the bank connector, as last checked. */
    @GetMapping("/integrations/status")
    fun integrationStatus(@RequestHeader(TENANT) tenant: String): Map<String, Any?> =
        mapOf("items" to integrations.list(tenant), "next_cursor" to null, "expiries" to settings.expiries(tenant))

    @GetMapping("/payments")
    fun searchPayments(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) status: String?,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
        @RequestParam(name = "device_id", required = false) deviceIds: List<String>?,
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
            deviceIds = deviceIds.orEmpty().flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() },
            amountMin = amountMin,
            amountMax = amountMax,
            from = from,
            to = to,
            limit = limit,
            cursor = cursor,
        ),
    )

    /** gateway-v1 `getPaymentMessages` (TX-05, ADR-0075). */
    @GetMapping("/payments/{id}/messages")
    fun paymentMessages(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = trail.read(tenant, id, limit, cursor)

    /** gateway-v1 `getPaymentEvidence` (TX-06, ADR-0076): the signature, checked again now. */
    @GetMapping("/payments/{id}/evidence")
    fun paymentEvidence(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> = evidence.read(tenant, id)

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

    /** gateway-v1 `openDispute` (EX-08, ADR-0063): one person opens a customer dispute; it moves no money. */
    @PostMapping("/payments/{id}/disputes")
    fun openDispute(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<Map<String, Any?>> {
        val maker = actor(actorSub, actorBase)
        val idem = key(key)
        val body = try {
            strict.readValue<DisputeOpen>(raw)
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(payments.openDispute(tenant, id, body, maker, idem))
    }

    @GetMapping("/exceptions")
    fun listExceptions(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(name = "payment_id", required = false) paymentId: String?,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = exceptions.list(tenant, csv(status), csv(type), paymentId, limit, cursor)

    @PatchMapping("/exceptions/{id}")
    fun updateException(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestBody body: ExceptionUpdate,
    ): Map<String, Any?> = exceptions.update(tenant, id, body, actor(actorSub, actorBase), key(key))

    @PostMapping("/exceptions/{id}/fixes")
    fun applyExceptionFix(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actorSub: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) actorBase: String?,
        @RequestHeader(name = "X-FacePal-Checker-Sub", required = false) checkerSub: String?,
        @RequestHeader(name = "X-FacePal-Checker-Base", required = false) checkerBase: String?,
        @RequestBody body: ExceptionFixRequest,
    ): Map<String, Any?> = exceptions.fix(
        tenant,
        id,
        body,
        actor(actorSub, actorBase),
        checkerSub?.let {
            Signer(it, checkerBase)
        },
        key(key),
    ) { fix, paymentId -> if (fix == "adjust_fee") payments.adjustFee(paymentId, tenant) }

    private fun csv(v: String?): List<String> = v?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    /** gateway-api sets these after verifying the signed header; without them nobody acted. */
    private fun actor(sub: String?, base: String?): Signer =
        sub?.let { Signer(it, base) } ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a change needs an acting user")

    private fun key(k: String?): String = k?.takeIf { it.length in 1..80 }
        ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")

    companion object {
        private const val ACTOR_SUB = "X-FacePal-Actor-Sub"
        private const val ACTOR_BASE = "X-FacePal-Actor-Base"
        private const val CHECKER_SUB = "X-FacePal-Checker-Sub"
        private const val CHECKER_BASE = "X-FacePal-Checker-Base"
    }
}

/** gateway-v1 `RetryRequest`: the note stays in the BFF's audit log. */
data class DashboardRetry(val note: String? = null)

/** gateway-v1 `RecallRequest`; the reason is checked by `Recalls`. */
data class DashboardRecall(@JsonProperty("reason_code") val reasonCode: String, val note: String? = null)

/** gateway-v1 `RefundRequest`; amounts are decimal strings, checked by `Refunds`. */
data class DashboardRefund(
    @JsonProperty("payment_id") val paymentId: String,
    val amount: String,
    val currency: String,
    val note: String? = null,
)
