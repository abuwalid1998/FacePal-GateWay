package example.facepal.transactionengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.payments.BankResult
import example.facepal.transactionengine.payments.Handoff
import example.facepal.transactionengine.payments.HoldDecision
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.payments.Views
import example.facepal.transactionengine.refunds.RefundRequest
import example.facepal.transactionengine.refunds.Refunds
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/**
 * `getPayment` (payment-v1, routed by the cell router) for the payer's and the merchant's bank;
 * in-cell: the hand-over from the payment request service and the bank's result callback
 * (the connector's job from stage O).
 */
@RestController
class PaymentController(private val payments: Payments, private val refunds: Refunds, mapper: ObjectMapper) {
    private val strict =
        mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @GetMapping("/v1/payments/{paymentId}")
    fun get(@RequestHeader(TENANT) tenant: String, @PathVariable paymentId: String): Map<String, Any?> =
        Views.payment(payments.get(paymentId, tenant))

    @PostMapping("/internal/v1/payments")
    fun accept(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<String> {
        val answer = payments.accept(read<Handoff>(raw), key, IdempotentResponses.fingerprint("handoff", raw))
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    /**
     * A held payment's decision (stage S): the fraud centre of the payer's bank, behind the
     * dashboard's `decideHold` (gateway-v1), routed in-cell with the bank in X-FacePal-Tenant.
     */
    @PostMapping("/internal/v1/payments/{paymentId}/hold-decisions")
    fun decideHold(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable paymentId: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val answer = payments.decideHold(paymentId, tenant, read<HoldDecision>(raw), key, IdempotentResponses.fingerprint("hold", raw))
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    /** Refunds from the merchant API (ADR-0017), which has checked who the merchant is. */
    @PostMapping("/internal/v1/refunds")
    fun refund(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<String> {
        val answer = refunds.create(read<RefundRequest>(raw), key, IdempotentResponses.fingerprint("refund", raw))
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    /** One callback for both: a refund is a transfer of its own, named by its rf_ ID. */
    /**
     * `submitBankResult` (payment-v1, ADR-0019): a bank's connector reports the final status, routed
     * by the cell router only for the connector's certificate. The bank must be the one that was
     * instructed; any other bank learns nothing, not even that the payment exists.
     */
    @PostMapping("/v1/bank-results")
    fun submitBankResult(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<Void> {
        if (key.isBlank() ||
            key.length > 255
        ) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        }
        apply(read(raw), tenant)
        return ResponseEntity.noContent().build()
    }

    /** In-cell callback of the bank simulator (bank-mode sim): no tenant to check. */
    @PostMapping("/internal/v1/bank-results")
    fun bankResult(@RequestBody raw: String): ResponseEntity<Void> {
        apply(read(raw), null)
        return ResponseEntity.noContent().build()
    }

    /**
     * The token service's result on the card rail (ADR-0025): CREDITED once the acquirer approved.
     * In-cell only (the network policy admits the token service); card payments only.
     */
    @PostMapping("/internal/v1/card-results")
    fun cardResult(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<Void> {
        val result = read<BankResult>(raw)
        if (!RESULT_ID.matches(result.paymentId) || !result.paymentId.startsWith("pay_")) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "payment_id")
        }
        payments.cardResult(result)
        return ResponseEntity.noContent().build()
    }

    private fun apply(result: BankResult, tenant: String?) {
        if (!RESULT_ID.matches(result.paymentId)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "payment_id")
        if (result.paymentId.startsWith("rf_")) {
            refunds.bankResult(result.paymentId, result.status, result.reasonCode, tenant)
        } else {
            payments.bankResult(result, tenant)
        }
    }

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        private val RESULT_ID = Regex("^(pay|rf)_[0-9A-HJKMNP-TV-Z]{26}$")
    }
}
