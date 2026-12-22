package example.facepal.transactionengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.api.PaymentController.Companion.TENANT
import example.facepal.transactionengine.reconciliation.Outcomes
import example.facepal.transactionengine.reconciliation.ReconciliationRecords
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody

/**
 * In-cell, for the reconciliation service only (ADR-0034): FacePal's records for one bank, and
 * the run's outcomes. The bank is in X-FacePal-Tenant.
 */
@RestController
@RequestMapping("/internal/v1/reconciliation")
class ReconciliationController(private val records: ReconciliationRecords, mapper: ObjectMapper) {
    private val strict =
        mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @GetMapping("/records")
    fun records(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(defaultValue = "bank") rail: String,
    ): ResponseEntity<StreamingResponseBody> {
        if (rail !in ReconciliationRecords.RAILS) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "rail is bank or card")
        val (f, t) = records.window(from, to)
        return ResponseEntity
            .ok()
            .contentType(MediaType("text", "csv"))
            .body(StreamingResponseBody { out -> records.export(tenant, f, t, out, rail) })
    }

    @PostMapping("/outcomes")
    fun outcomes(
        @RequestHeader(TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val o =
            runCatching { strict.readValue(raw, Outcomes::class.java) }
                .getOrElse { throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "body") }
        val answer = records.apply(tenant, o, key, raw)
        return ResponseEntity.status(answer.status).contentType(MediaType.APPLICATION_JSON).body(answer.body)
    }
}
