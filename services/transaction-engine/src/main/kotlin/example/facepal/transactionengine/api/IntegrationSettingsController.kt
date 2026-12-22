package example.facepal.transactionengine.api

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.api.PaymentController.Companion.TENANT
import example.facepal.transactionengine.integrations.IntegrationSettings
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** gateway-v1 connection settings (IN-04 to IN-06, ADR-0077), reached only through gateway-api. */
@RestController
@RequestMapping("/internal/gateway/v1/integrations/{service}")
class IntegrationSettingsController(private val settings: IntegrationSettings, private val mapper: ObjectMapper) {
    @GetMapping("/settings")
    fun read(@RequestHeader(TENANT) tenant: String, @PathVariable service: String): Map<String, Any?> = settings.read(tenant, service)

    @GetMapping("/settings/history")
    fun history(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable service: String,
        @RequestParam(required = false, defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = settings.history(tenant, service, limit, cursor)

    @GetMapping("/connection")
    fun check(@RequestHeader(TENANT) tenant: String, @PathVariable service: String): Map<String, Any?> = settings.check(tenant, service)

    @PutMapping("/settings")
    fun put(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable service: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = "X-FacePal-Actor-Sub", required = false) actor: String?,
        @RequestHeader(name = "X-FacePal-Checker-Sub", required = false) checker: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        if (actor.isNullOrBlank()) throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "the acting user is missing")
        if (checker.isNullOrBlank()) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "this action needs a second person")
        if (checker == actor) throw ApiProblem(HttpStatus.FORBIDDEN, "SAME_PERSON", "the checker cannot be the maker (BR-09)")
        if (key.isNullOrBlank() || key.length > 128) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "Idempotency-Key is required")
        }
        val body = runCatching { mapper.readTree(raw) }.getOrNull()?.takeIf { wellFormed(it, service) }
            ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        val values = body["settings"].properties().associate { it.key to it.value.asText() }
        val answer =
            settings.put(
                tenant,
                service,
                body["version"].asInt(),
                values,
                actor,
                checker,
                key,
                IdempotentResponses.fingerprint("integration-settings", service, raw),
            )
        return ResponseEntity.status(answer.status).contentType(MediaType.APPLICATION_JSON).body(answer.body)
    }

    private fun wellFormed(b: JsonNode, service: String): Boolean = b.isObject &&
        b.properties().all { it.key in setOf("service", "version", "settings") } &&
        (!b.has("service") || b["service"].asText() == service) &&
        b.path("version").isInt &&
        b["version"].asInt() >= 0 &&
        b.path("settings").isObject &&
        b["settings"].size() <= 40 &&
        b["settings"].all { it.isTextual }
}
