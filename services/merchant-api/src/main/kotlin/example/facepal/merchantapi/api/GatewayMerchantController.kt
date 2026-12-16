package example.facepal.merchantapi.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.dashboard.MerchantDirectory
import example.facepal.merchantapi.dashboard.PaymentFilter
import example.facepal.merchantapi.dashboard.Staff
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * gateway-v1 Merchants (ME-01 to ME-03, ADR-0044), reached only through gateway-api, which
 * verified the bank's client, the acting user and, to suspend or reinstate, the checker, and
 * forwards them as X-FacePal-Actor-* and X-FacePal-Checker-*. The network policy admits
 * gateway-api here; the cell router never routes /internal paths.
 */
@RestController
@RequestMapping("/internal/gateway/v1/merchants")
class GatewayMerchantController(private val merchants: MerchantDirectory, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @GetMapping
    fun list(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) q: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = merchants.list(tenant, status, q, limit(limit), cursor)

    @GetMapping("/{id}")
    fun get(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> = merchants.get(tenant, id)

    @GetMapping("/{id}/payments")
    fun payments(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false) limit: String?,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> =
        merchants.payments(tenant, id, PaymentFilter(status, instant(from, "from"), instant(to, "to"), limit(limit), cursor))

    @PostMapping("/{id}/suspensions")
    fun suspend(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checker: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key?.takeIf { it.length in 1..255 }
            ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        val reason =
            try {
                strict.readValue<SuspensionBody>(raw).reason
            } catch (e: Exception) {
                null
            } ?: throw MerchantDirectory.invalid("request body")
        val answer =
            merchants.suspend(
                tenant,
                id,
                reason,
                who,
                checker(checker, checkerBase),
                k,
                IdempotentResponses.fingerprint("merchant-suspend", id, raw),
            )
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    @DeleteMapping("/{id}/suspensions/{suspensionId}")
    fun reinstate(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @PathVariable suspensionId: String,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checker: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
    ): ResponseEntity<Void> {
        merchants.reinstate(tenant, id, suspensionId, actor(actor, base), checker(checker, checkerBase))
        return ResponseEntity.noContent().build()
    }

    data class SuspensionBody(val reason: String? = null)

    private fun actor(sub: String?, base: String?): Staff = sub?.takeIf { it.isNotBlank() }?.let { Staff(it, base) }
        ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a dashboard user must act")

    private fun checker(sub: String?, base: String?): Staff? = sub?.takeIf { it.isNotBlank() }?.let { Staff(it, base) }

    private fun limit(raw: String?): Int = raw?.let { it.toIntOrNull() ?: throw MerchantDirectory.invalid("limit") } ?: 50

    private fun instant(raw: String?, field: String): Instant? = raw?.let {
        runCatching { Instant.parse(it) }.getOrNull() ?: throw MerchantDirectory.invalid(field)
    }

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        const val ACTOR_SUB = "X-FacePal-Actor-Sub"
        const val ACTOR_BASE = "X-FacePal-Actor-Base"
        const val CHECKER_SUB = "X-FacePal-Checker-Sub"
        const val CHECKER_BASE = "X-FacePal-Checker-Base"
    }
}
