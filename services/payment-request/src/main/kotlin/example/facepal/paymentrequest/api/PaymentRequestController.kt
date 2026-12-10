package example.facepal.paymentrequest.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.paymentrequest.PublicKeys
import example.facepal.paymentrequest.requests.ApprovalSubmission
import example.facepal.paymentrequest.requests.CreateRequest
import example.facepal.paymentrequest.requests.PaymentRequests
import example.facepal.paymentrequest.settings.SdkSettings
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
 * payment-v1: createPaymentRequest, getPaymentRequest, cancelPaymentRequest, submitApproval,
 * getSdkSettings, getJwks. The caller's bank arrives in X-FacePal-Tenant, set by the cell router after it
 * authenticated the caller (stage G); nothing else here decides who the caller is.
 */
@RestController
class PaymentRequestController(
    private val requests: PaymentRequests,
    private val keys: PublicKeys,
    private val settings: SdkSettings,
    mapper: ObjectMapper,
) {
    // additionalProperties: false in the contract.
    private val strict = mapper.copy().enable(
        DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
    ).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @PostMapping("/v1/payment-requests")
    fun create(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val body = read<CreateRequest>(raw)
        check(body.merchantId.length <= 40 && body.terminalId.length <= 40, "merchant_id and terminal_id are at most 40 characters")
        check((body.orderReference?.length ?: 0) <= 35, "order_reference is at most 35 characters")
        check(body.channel == null || body.channel in CHANNELS, "channel must be one of $CHANNELS")
        check((body.payerAlias?.length ?: 0) <= 64, "payer_alias is at most 64 characters")
        val answer = requests.create(tenant, key, body, IdempotentResponses.fingerprint("create", raw))
        val id = if (answer.status == 201) strict.readTree(answer.body)["id"].asText() else null
        return render(answer, location = id?.let { "/v1/payment-requests/$it" })
    }

    @GetMapping("/v1/payment-requests/{requestId}")
    fun get(@PathVariable requestId: String): Map<String, Any?> = requests.forPayer(requestId)

    @PostMapping("/v1/payment-requests/{requestId}/cancellations")
    fun cancel(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable requestId: String,
        @RequestBody(required = false) raw: String?,
    ): ResponseEntity<String> {
        if (!raw.isNullOrBlank()) {
            val reason = read<Map<String, String>>(raw)
            check(reason.keys.all { it == "reason" } && (reason["reason"]?.length ?: 0) <= 140, "only reason, at most 140 characters")
        }
        return render(requests.cancel(tenant, requestId, key, IdempotentResponses.fingerprint("cancel", requestId, raw ?: "")))
    }

    @PostMapping("/v1/payment-requests/{requestId}/approval")
    fun approve(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable requestId: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val body = read<ApprovalSubmission>(raw)
        check(body.approvalJws.length in 1..8192 && body.livenessEvidence.length in 1..16384, "approval_jws or liveness_evidence too long")
        return render(requests.approve(tenant, requestId, key, body, IdempotentResponses.fingerprint("approval", requestId, raw)))
    }

    /** getSdkSettings: public, signed with the link key; the SDK checks it against the JWKS (ADR-0020). */
    @GetMapping("/v1/sdk-settings/{tenantId}")
    fun sdkSettings(@PathVariable tenantId: String): ResponseEntity<Map<String, String>> {
        val jws = settings.forTenant(tenantId) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "no such bank")
        return ResponseEntity.ok().header("Cache-Control", "public, max-age=300").body(mapOf("settings_jws" to jws))
    }

    @GetMapping("/.well-known/jwks.json")
    fun jwks(): Map<String, Any> = mapOf("keys" to keys.all().map { it.toPublicJWK().toJSONObject() })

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
        val CHANNELS = setOf("pos_nfc_qr", "pos_push", "online")
    }
}
