package example.facepal.fpidvault.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.customers.Actor
import example.facepal.fpidvault.customers.BlockIn
import example.facepal.fpidvault.customers.Customers
import example.facepal.fpidvault.customers.LimitsChange
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 Customers (CU-01 to CU-06, ADR-0043), reached only through gateway-api, which
 * verified the bank's client, the acting user and, to lift a block or change limits, the checker,
 * and forwards them as X-FacePal-Actor-* and X-FacePal-Checker-*. The network policy admits
 * gateway-api here besides the edge and the trust engine.
 */
@RestController
@RequestMapping("/internal/gateway/v1/customers/{fpid}")
class CustomerController(private val customers: Customers, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @GetMapping
    fun get(@RequestHeader(TENANT) tenant: String, @PathVariable fpid: String): Map<String, Any?> = customers.get(tenant, fpid)

    @PostMapping("/blocks")
    fun block(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable fpid: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val b = read<BlockBody>(raw)
        val block = BlockIn(b.scope ?: throw invalid("scope"), b.deviceId, b.reasonCode, b.reason ?: throw invalid("reason"), b.expiresAt)
        return render(customers.block(tenant, fpid, block, who, k, IdempotentResponses.fingerprint("customer-block", fpid, raw)))
    }

    @DeleteMapping("/blocks/{blockId}")
    fun unblock(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable fpid: String,
        @PathVariable blockId: String,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checker: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
    ): ResponseEntity<Void> {
        customers.unblock(tenant, fpid, blockId, actor(actor, base), checker(checker, checkerBase))
        return ResponseEntity.noContent().build()
    }

    @PatchMapping("/limits")
    fun limits(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable fpid: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestHeader(name = CHECKER_SUB, required = false) checker: String?,
        @RequestHeader(name = CHECKER_BASE, required = false) checkerBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val b = read<LimitsBody>(raw)
        val l = LimitsChange(
            b.perPayment ?: throw invalid("per_payment"),
            b.perDay ?: throw invalid("per_day"),
            b.currency ?: throw invalid("currency"),
        )
        val fp = IdempotentResponses.fingerprint("customer-limits", fpid, raw)
        return render(customers.changeLimits(tenant, fpid, l, who, checker(checker, checkerBase), k, fp))
    }

    @PostMapping("/re-enrolments")
    fun reEnrol(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable fpid: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val reason = read<ReEnrolmentBody>(raw).reason ?: throw invalid("reason")
        return render(
            customers.forceReEnrolment(tenant, fpid, reason, who, k, IdempotentResponses.fingerprint("customer-reenrolment", fpid, raw)),
        )
    }

    data class BlockBody(
        val scope: String? = null,
        val deviceId: String? = null,
        val reasonCode: String? = null,
        val reason: String? = null,
        val expiresAt: String? = null,
    )

    data class LimitsBody(val perPayment: String? = null, val perDay: String? = null, val currency: String? = null)

    data class ReEnrolmentBody(val reason: String? = null)

    private fun actor(sub: String?, base: String?): Actor = sub?.takeIf { it.isNotBlank() }?.let { Actor(it, base) }
        ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a dashboard user must act")

    private fun checker(sub: String?, base: String?): Actor? = sub?.takeIf { it.isNotBlank() }?.let { Actor(it, base) }

    private fun key(k: String?): String = k?.takeIf { it.length in 1..255 }
        ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    private fun render(answer: StoredResponse): ResponseEntity<String> {
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        const val ACTOR_SUB = "X-FacePal-Actor-Sub"
        const val ACTOR_BASE = "X-FacePal-Actor-Base"
        const val CHECKER_SUB = "X-FacePal-Checker-Sub"
        const val CHECKER_BASE = "X-FacePal-Checker-Base"
    }
}
