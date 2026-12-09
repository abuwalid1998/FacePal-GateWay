package example.facepal.fpidvault.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.enrolment.CreateEnrolment
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.Revocation
import example.facepal.fpidvault.enrolment.Validation
import example.facepal.kit.ApiProblem
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/**
 * payment-v1 for the bank connector: createEnrolment, revokeDevice, switchOffFacePal. The
 * caller's bank arrives in X-FacePal-Tenant, set by the cell router after it authenticated the
 * connector (stage G); a bank sees and changes only its own customers.
 */
@RestController
class EnrolmentController(private val enrolments: Enrolments, private val meters: MeterRegistry, mapper: ObjectMapper) {
    // additionalProperties: false in the contract.
    private val strict =
        mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @PostMapping("/v1/enrolments")
    fun enrol(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val body = read<CreateEnrolment>(raw)
        Validation.enrolment(body)
        val answer =
            try {
                enrolments.enrol(tenant, key, body, IdempotentResponses.fingerprint("enrolment", raw))
            } catch (e: ApiProblem) {
                meters.counter("facepal.fpid_vault.enrolments", "result", e.code).increment()
                throw e
            }
        meters.counter("facepal.fpid_vault.enrolments", "result", "ENROLLED").increment()
        return render(answer)
    }

    @PostMapping("/v1/devices/{deviceId}/revocations")
    fun revoke(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable deviceId: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val body = read<Revocation>(raw)
        Validation.revocation(body)
        val answer = enrolments.revoke(tenant, deviceId, key, body, IdempotentResponses.fingerprint("revocation", deviceId, raw))
        meters.counter("facepal.fpid_vault.revocations", "reason", body.reason).increment()
        return render(answer)
    }

    /** DELETE is idempotent by itself: a repeat finds the FPID switched off and answers 204 again. */
    @DeleteMapping("/v1/fpids/{fpid}")
    fun switchOff(@RequestHeader(TENANT) tenant: String, @PathVariable fpid: String): ResponseEntity<Void> {
        enrolments.switchOff(tenant, fpid)
        return ResponseEntity.noContent().build()
    }

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    private fun render(answer: StoredResponse): ResponseEntity<String> {
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    companion object {
        const val TENANT = "X-FacePal-Tenant"
    }
}
