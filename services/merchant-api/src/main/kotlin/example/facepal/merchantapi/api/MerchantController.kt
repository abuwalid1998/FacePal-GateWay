package example.facepal.merchantapi.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.payments.MerchantCreate
import example.facepal.merchantapi.payments.MerchantPayments
import example.facepal.merchantapi.payments.PaymentFact
import example.facepal.merchantapi.payments.RefundCreate
import example.facepal.merchantapi.registry.Caller
import example.facepal.merchantapi.registry.Registry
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

/**
 * merchant-v1 (contracts/openapi/merchant-v1.yaml). The cell router has authenticated the caller
 * and names it: X-FacePal-Tenant (its bank), X-FacePal-Caller (`merchant` for a merchant's OAuth
 * client, `mtls` for a terminal certificate) and X-FacePal-Client (the client ID or subject).
 */
@RestController
class MerchantController(private val payments: MerchantPayments, private val registry: Registry, mapper: ObjectMapper) {
    private val strict =
        mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @PostMapping("/v1/payment-requests")
    fun create(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER) caller: String,
        @RequestHeader(CLIENT) client: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val c = registry.caller(tenant, caller, client)
        val body = read<MerchantCreate>(raw)
        check(body.terminalId.length in 1..40, "terminal_id is 1 to 40 characters")
        check((body.orderReference?.length ?: 0) <= 35, "order_reference is at most 35 characters")
        check(body.channel == null || body.channel in CHANNELS, "channel must be one of $CHANNELS")
        check((body.payerAlias?.length ?: 0) <= 64, "payer_alias is at most 64 characters")
        val answer = payments.create(c, key, body, IdempotentResponses.fingerprint("create", raw))
        val id = if (answer.status == 201) strict.readTree(answer.body)["id"].asText() else null
        return render(answer, id?.let { "/v1/payment-requests/$it/result" })
    }

    @GetMapping("/v1/payment-requests/{requestId}/result")
    fun result(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER) caller: String,
        @RequestHeader(CLIENT) client: String,
        @PathVariable requestId: String,
        @RequestParam(defaultValue = "25") wait: Int,
    ): Map<String, Any?> = payments.result(registry.caller(tenant, caller, client), requestId, wait)

    @PostMapping("/v1/payment-requests/{requestId}/cancellations")
    fun cancel(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER) caller: String,
        @RequestHeader(CLIENT) client: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable requestId: String,
    ): ResponseEntity<String> = render(
        payments.cancel(registry.caller(tenant, caller, client), requestId, key, IdempotentResponses.fingerprint("cancel", requestId)),
    )

    @PostMapping("/v1/refunds")
    fun refund(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER) caller: String,
        @RequestHeader(CLIENT) client: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val c: Caller = registry.caller(tenant, caller, client)
        return render(payments.refund(c, key, read<RefundCreate>(raw), IdempotentResponses.fingerprint("refund", raw)))
    }

    @GetMapping("/v1/terminals")
    fun terminals(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(CALLER) caller: String,
        @RequestHeader(CLIENT) client: String,
    ): Map<String, Any> {
        val c = registry.caller(tenant, caller, client)
        val items =
            registry
                .terminals(c.merchant.id)
                .filter { c.terminalId == null || it.id == c.terminalId }
                .map { linkedMapOf("id" to it.id, "location" to it.location, "status" to it.status).filterValues { v -> v != null } }
        return mapOf("items" to items)
    }

    /** Facts from the transaction engine (in-cell only; ADR-0017). Repeats are ignored. */
    @PostMapping("/internal/v1/payment-events")
    fun fact(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<Void> {
        val fact = read<PaymentFact>(raw)
        check(fact.id == key, "Idempotency-Key must be the fact ID")
        payments.intake(fact)
        return ResponseEntity.noContent().build()
    }

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    private fun check(ok: Boolean, detail: String) {
        if (!ok) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
    }

    private fun render(answer: StoredResponse, location: String? = null): ResponseEntity<String> {
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        val builder = ResponseEntity.status(answer.status).contentType(type)
        location?.let { builder.header("Location", it) }
        return builder.body(answer.body)
    }

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        const val CALLER = "X-FacePal-Caller"
        const val CLIENT = "X-FacePal-Client"
        val CHANNELS = setOf("pos_nfc_qr", "pos_push", "online")
    }
}
