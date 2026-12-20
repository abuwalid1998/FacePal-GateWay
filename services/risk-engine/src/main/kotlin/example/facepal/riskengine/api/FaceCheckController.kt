package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

data class FaceCheckLabel(val label: String, val note: String? = null)

/**
 * gateway-v1 `listFaceChecks`, `getFaceCheck`, `labelFaceCheck` and `getFaceCheckStats`
 * (ADR-0040), reached only through gateway-api, which has checked that the caller is the bank's
 * dashboard and, for a label, the signed acting user and role. The bank is X-FacePal-Tenant.
 */
@RestController
@RequestMapping("/internal/gateway/v1")
class FaceCheckController(private val checks: FaceChecks, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    @GetMapping("/face-checks")
    fun list(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) result: String?,
        @RequestParam(name = "fraud_type", required = false) fraudType: String?,
        @RequestParam(name = "fraud_only", required = false, defaultValue = "false") fraudOnly: Boolean,
        @RequestParam(name = "device_model", required = false) deviceModel: String?,
        @RequestParam(name = "sdk_version", required = false) sdkVersion: String?,
        @RequestParam(name = "device_id", required = false) deviceIds: List<String>?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam allParams: Map<String, String>,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        val results = csv(result).onEach { check(it in FaceChecks.RESULTS, "result") }
        val types = csv(fraudType).onEach { check(it in FaceChecks.FRAUD_TYPES, "fraud_type") }
        check((deviceModel?.length ?: 1) in 1..64, "device_model")
        check((sdkVersion?.length ?: 1) in 1..20, "sdk_version")
        val devices = deviceIds.orEmpty().flatMap { it.split(",") }.map { it.trim() }.filter { it.isNotEmpty() }
        check(devices.size <= 20 && devices.all { it.length <= 80 }, "device_id")
        val scores = FaceChecks.SCORE_COLUMNS.keys.mapNotNull { s ->
            val min = allParams["${s}_min"]?.let { score(it, "${s}_min") }
            val max = allParams["${s}_max"]?.let { score(it, "${s}_max") }
            if (min == null && max == null) return@mapNotNull null
            val range = (min ?: 0.0)..(max ?: 1.0)
            check(range.start <= range.endInclusive, "${s}_min")
            s to range
        }.toMap()
        val filter =
            FaceCheckFilter(results, types, fraudOnly, deviceModel, sdkVersion, instant(from, "from"), instant(to, "to"), scores, devices)
        return checks.list(tenant, filter, limit, cursor)
    }

    @GetMapping("/face-checks/{id}")
    fun get(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> {
        if (!FaceChecks.ID.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "FACE_CHECK_NOT_FOUND", "no such face check")
        return checks.get(tenant, id)
    }

    @PostMapping("/face-checks/{id}/labels")
    fun label(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = "X-FacePal-Actor-Sub", required = false) actor: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        if (actor.isNullOrBlank()) throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "a label needs an acting user")
        val k = key?.takeIf { it.length in 1..255 }
            ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        if (!FaceChecks.ID.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "FACE_CHECK_NOT_FOUND", "no such face check")
        val body = try {
            strict.readValue<FaceCheckLabel>(raw)
        } catch (e: Exception) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
        }
        val answer = checks.label(tenant, id, body.label, body.note, k, IdempotentResponses.fingerprint("face-check-label:$id", raw))
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    @GetMapping("/face-check-stats")
    fun stats(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
    ): Map<String, Any?> = checks.stats(tenant, instant(from, "from"), instant(to, "to"))

    /** gateway-v1 `getSdkDeviceSummary` (IN-09, ADR-0062): phones per rollout version, counts only. */
    @GetMapping("/sdk/devices/summary")
    fun deviceSummary(@RequestHeader(TENANT) tenant: String): Map<String, Any?> = checks.deviceSummary(tenant)

    private fun csv(v: String?): List<String> = v?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private fun score(v: String, field: String): Double = v.toDoubleOrNull()?.takeIf { it in 0.0..1.0 } ?: throw invalid(field)

    private fun instant(v: String?, field: String): Instant? = v?.let {
        runCatching { Instant.parse(it) }.getOrElse { throw invalid(field) }
    }

    private fun check(ok: Boolean, field: String) {
        if (!ok) throw invalid(field)
    }

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val TENANT = "X-FacePal-Tenant"
    }
}
