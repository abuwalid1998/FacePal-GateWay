package example.facepal.transactionengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.payments.BankResult
import example.facepal.transactionengine.payments.Handoff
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

    /** Refunds from the merchant API (ADR-0017), which has checked who the merchant is. */
    @PostMapping("/internal/v1/refunds")
    fun refund(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<String> {
        val answer = refunds.create(read<RefundRequest>(raw), key, IdempotentResponses.fingerprint("refund", raw))
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    /** One callback for both: a refund is a transfer of its own, named by its rf_ ID. */
    @PostMapping("/internal/v1/bank-results")
    fun bankResult(@RequestBody raw: String): ResponseEntity<Void> {
        val result = read<BankResult>(raw)
        if (result.paymentId.startsWith("rf_")) {
            refunds.bankResult(result.paymentId, result.status, result.reasonCode)
        } else {
            payments.bankResult(result)
        }
        return ResponseEntity.noContent().build()
    }

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    companion object {
        const val TENANT = "X-FacePal-Tenant"
    }
}
