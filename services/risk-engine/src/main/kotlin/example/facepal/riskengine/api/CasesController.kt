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
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/**
 * gateway-v1 fraud cases (FD-04 to FD-06, FD-10, ADR-0041), reached only through gateway-api,
 * which verified the acting user (and, to close as fraud, the checker) before forwarding them
 * as X-FacePal-Actor-* and X-FacePal-Checker-*.
 */
@RestController
@RequestMapping("/internal/gateway/v1/fraud/cases")
class CasesController(private val cases: Cases, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @GetMapping
    fun list(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        val statuses = status?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (statuses.any { it !in Cases.STATUSES }) throw invalid("status")
        return cases.list(tenant, statuses, limit, cursor)
    }

    @GetMapping("/{id}")
    fun get(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> = cases.get(tenant, id)

    @PostMapping
    fun create(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val b = read<CreateBody>(raw)
        val c = CaseCreate(b.paymentIds ?: throw invalid("payment_ids"), b.note, b.title, b.alertIds.orEmpty())
        return render(cases.create(tenant, c, who, k, IdempotentResponses.fingerprint("fraud-case:create", raw)))
    }

    @PatchMapping("/{id}")
    fun update(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestHeader(name = "X-FacePal-Checker-Sub", required = false) checker: String?,
        @RequestHeader(name = "X-FacePal-Checker-Base", required = false) checkerBase: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val b = read<UpdateBody>(raw)
        val signedChecker = checker?.takeIf { it.isNotBlank() }?.let { Signed(it, checkerBase) }
        val u = CaseUpdate(b.status, b.closureReason, b.note)
        return render(cases.update(tenant, id, u, who, signedChecker, k, IdempotentResponses.fingerprint("fraud-case:$id", raw)))
    }

    @PostMapping("/{id}/entries")
    fun addEntry(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val b = read<EntryBody>(raw)
        val e = CaseEntryCreate(
            b.kind ?: throw invalid("kind"),
            b.text,
            b.taskId,
            b.evidence?.let { Evidence(it.name ?: "", it.reference ?: "", it.sha256 ?: "") },
            b.paymentIds.orEmpty(),
            b.parties?.let { Parties(it.fpids.orEmpty(), it.deviceIds.orEmpty(), it.merchantIds.orEmpty()) },
        )
        return render(cases.addEntry(tenant, id, e, who, k, IdempotentResponses.fingerprint("fraud-case-entry:$id", raw)))
    }

    @PostMapping("/{id}/referrals")
    fun refer(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = ACTOR_SUB, required = false) actor: String?,
        @RequestHeader(name = ACTOR_BASE, required = false) base: String?,
        @RequestBody(required = false) raw: String?,
    ): ResponseEntity<String> {
        val who = actor(actor, base)
        val k = key(key)
        val body = raw?.takeIf { it.isNotBlank() } ?: "{}"
        val b = read<ReferralBody>(body)
        return render(cases.refer(tenant, id, b.note, who, k, IdempotentResponses.fingerprint("fraud-case-referral:$id", body)))
    }

    data class CreateBody(
        @JsonProperty("payment_ids") val paymentIds: List<String>? = null,
        val note: String? = null,
        val title: String? = null,
        @JsonProperty("alert_ids") val alertIds: List<String>? = null,
    )

    data class UpdateBody(
        val status: String? = null,
        @JsonProperty("closure_reason") val closureReason: String? = null,
        val note: String? = null,
    )

    data class EvidenceBody(val name: String? = null, val reference: String? = null, val sha256: String? = null)

    data class PartiesBody(
        val fpids: List<String>? = null,
        @JsonProperty("device_ids") val deviceIds: List<String>? = null,
        @JsonProperty("merchant_ids") val merchantIds: List<String>? = null,
    )

    data class EntryBody(
        val kind: String? = null,
        val text: String? = null,
        @JsonProperty("task_id") val taskId: String? = null,
        val evidence: EvidenceBody? = null,
        @JsonProperty("payment_ids") val paymentIds: List<String>? = null,
        val parties: PartiesBody? = null,
    )

    data class ReferralBody(val note: String? = null)

    private fun actor(sub: String?, base: String?): Signed = sub?.takeIf { it.isNotBlank() }?.let { Signed(it, base) }
        ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a change needs an acting user")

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
    }
}
