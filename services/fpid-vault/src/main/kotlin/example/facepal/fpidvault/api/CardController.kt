package example.facepal.fpidvault.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.fpidvault.cards.Cards
import example.facepal.fpidvault.cards.LinkCard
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
 * payment-v1 linkCard and unlinkCard (stage T, ADR-0025), from the customer's bank's connector.
 * The bank arrives in X-FacePal-Tenant, set by the cell router; a bank links cards only to its
 * own customers' FPIDs.
 */
@RestController
class CardController(private val cards: Cards, private val meters: MeterRegistry, mapper: ObjectMapper) {
    private val strict =
        mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)

    @PostMapping("/v1/fpids/{fpid}/cards")
    fun link(
        @RequestHeader(EnrolmentController.TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable fpid: String,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        requireKey(key)
        val body =
            try {
                strict.readValue<LinkCard>(raw)
            } catch (e: Exception) {
                throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
            }
        val answer = cards.link(tenant, fpid, key, body, IdempotentResponses.fingerprint("card-link", fpid, raw))
        meters.counter("facepal.fpid_vault.card_links", "status", answer.status.toString()).increment()
        return render(answer)
    }

    @DeleteMapping("/v1/fpids/{fpid}/cards/{cardRef}")
    fun unlink(
        @RequestHeader(EnrolmentController.TENANT) tenant: String,
        @RequestHeader("Idempotency-Key") key: String,
        @PathVariable fpid: String,
        @PathVariable cardRef: String,
    ): ResponseEntity<String> {
        requireKey(key)
        return render(cards.unlink(tenant, fpid, cardRef, key))
    }

    private fun requireKey(key: String) {
        if (key.isBlank() || key.length > 255) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        }
    }

    private fun render(answer: StoredResponse): ResponseEntity<String> {
        if (answer.status == 204) return ResponseEntity.noContent().build()
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }
}
