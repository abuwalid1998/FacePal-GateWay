package example.facepal.paymentrequest.api

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import example.facepal.paymentrequest.settings.RolloutChanges
import example.facepal.paymentrequest.settings.SdkSettings
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 getSdkSettings (IN-09, ADR-0059), putSdkSettings (IN-04, ADR-0060) and
 * listSdkSettingsHistory (IN-05, ADR-0061), reached only
 * through gateway-api, which checked the bank's dashboard client, the acting user and the checker,
 * names the bank in X-FacePal-Tenant and forwards the users as X-FacePal-Actor-Sub and
 * X-FacePal-Checker-Sub. contracts/callers.yaml admits gateway-api alone to this path.
 */
@RestController
class GatewaySdkController(private val settings: SdkSettings, private val changes: RolloutChanges, private val mapper: ObjectMapper) {
    @GetMapping(PATH)
    fun get(@RequestHeader(PaymentRequestController.TENANT) tenant: String): Map<String, Any?> = settings.view(tenant) ?: throw unknown()

    /** IN-05 (ADR-0061): the rollout's history, newest first, ending with the tenant file's version 0. */
    @GetMapping("$PATH/history")
    fun history(
        @RequestHeader(PaymentRequestController.TENANT) tenant: String,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        val n = if (limit ==
            null
        ) {
            20
        } else {
            limit.toIntOrNull()?.takeIf { it in 1..100 } ?: throw invalid("limit is a whole number from 1 to 100")
        }
        val before = cursor?.let { c -> c.toIntOrNull()?.takeIf { it >= 1 } ?: throw invalid("cursor is a version from a previous page") }
        return settings.history(tenant, before, n) { below, max -> changes.history(tenant, below, max) } ?: throw unknown()
    }

    @PutMapping(PATH)
    fun put(
        @RequestHeader(PaymentRequestController.TENANT) tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checker: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val maker =
            actor?.takeIf { it.isNotBlank() } ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a dashboard user must act")
        val k =
            key?.takeIf { it.isNotBlank() }
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key is required")
        val body =
            try {
                mapper.readValue<Map<String, Any?>>(raw)
            } catch (e: Exception) {
                throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "the body must be a JSON object")
            }
        val change = settings.change(tenant, body) ?: throw unknown()
        val answer =
            changes.apply(
                tenant,
                change,
                maker,
                checker?.takeIf {
                    it.isNotBlank()
                },
                k,
                IdempotentResponses.fingerprint("sdk-rollout", raw),
            ) {
                settings.view(tenant)!!
            }
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    private fun invalid(msg: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", msg)

    private fun unknown() = ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "no such bank")

    companion object {
        const val PATH = "/internal/gateway/v1/sdk/settings"
        const val ACTOR_SUB = "X-FacePal-Actor-Sub"
        const val CHECKER_SUB = "X-FacePal-Checker-Sub"
    }
}
