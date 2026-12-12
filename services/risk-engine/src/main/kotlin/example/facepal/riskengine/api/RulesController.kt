package example.facepal.riskengine.api

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Instant

/** gateway-v1 watchlists (FD-07) and rules (FD-08), through gateway-api only (ADR-0041). */
@RestController
@RequestMapping("/internal/gateway/v1/fraud")
class RulesController(private val watchlists: Watchlists, private val rules: Rules, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @GetMapping("/watchlists")
    fun getWatchlists(@RequestHeader(TENANT) tenant: String): Map<String, Any?> = watchlists.get(tenant)

    /** `entries` is authoritative; the three lists alone are read as entries without an expiry. */
    @PutMapping("/watchlists")
    fun putWatchlists(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who =
            actor?.takeIf { it.isNotBlank() } ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a change needs an acting user")
        val b = read<WatchlistsBody>(raw)
        val entries = b.entries?.map {
            val expires = it.expiresAt?.let { t -> runCatching { Instant.parse(t) }.getOrElse { throw invalid("entries.expires_at") } }
            WatchlistEntry(it.kind ?: throw invalid("entries.kind"), it.value ?: throw invalid("entries.value"), expires, it.reason)
        } ?: (
            b.fpids.orEmpty().map { WatchlistEntry("fpid", it) } +
                b.devices.orEmpty().map { WatchlistEntry("device", it) } +
                b.merchants.orEmpty().map { WatchlistEntry("merchant", it) }
            )
        return render(watchlists.put(tenant, entries, who, key(key), IdempotentResponses.fingerprint("fraud-watchlists", raw)))
    }

    @GetMapping("/rules")
    fun listRules(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> = rules.list(tenant, limit, cursor)

    /** Sent once a fraud manager approved it: the maker is the actor, the fraud manager the checker. */
    @PostMapping("/rules/proposals")
    fun propose(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = "X-FacePal-Actor-Base", required = false) base: String?,
        @RequestHeader(name = "X-FacePal-Checker-Sub", required = false) checker: String?,
        @RequestHeader(name = "X-FacePal-Checker-Base", required = false) checkerBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor?.takeIf { it.isNotBlank() }?.let { Signed(it, base) }
            ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a change needs an acting user")
        val k = key(key)
        val b = read<ProposalBody>(raw)
        val p =
            ProposalCreate(
                b.ruleId ?: throw invalid("rule_id"),
                b.proposedValue,
                b.proposedThreshold,
                b.currency,
                b.justification,
                b.evidence,
            )
        val approver = checker?.takeIf { it.isNotBlank() }?.let { Signed(it, checkerBase) }
        return render(rules.propose(tenant, p, who, approver, k, IdempotentResponses.fingerprint("fraud-rule", raw)))
    }

    data class EntryBody(
        val kind: String? = null,
        val value: String? = null,
        @JsonProperty("expires_at") val expiresAt: String? = null,
        val reason: String? = null,
        // Read-only fields a client may echo back from a GET; the engine keeps its own.
        @JsonProperty("added_at") val addedAt: String? = null,
        @JsonProperty("added_by") val addedBy: String? = null,
    )

    data class WatchlistsBody(
        val entries: List<EntryBody>? = null,
        val devices: List<String>? = null,
        val fpids: List<String>? = null,
        val merchants: List<String>? = null,
    )

    data class ProposalBody(
        @JsonProperty("rule_id") val ruleId: String? = null,
        @JsonProperty("proposed_value") val proposedValue: String? = null,
        @JsonProperty("proposed_threshold") val proposedThreshold: BigDecimal? = null,
        val currency: String? = null,
        val justification: String? = null,
        val evidence: String? = null,
    )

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
    }
}
