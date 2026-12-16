package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.time.Instant

/**
 * The Fraud centre's operations the risk engine owns (ADR-0041), reached only through gateway-api,
 * which has checked the bank's dashboard client and, for a write, the signed acting user and
 * role. The bank is X-FacePal-Tenant; every read and write is scoped to it.
 */
@RestController
@RequestMapping("/internal/gateway/v1")
class FraudController(private val alerts: Alerts, private val assessments: Assessments, mapper: ObjectMapper) {
    private val strict = mapper.copy().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

    /** FD-02: score, band, model version and reasons. */
    @GetMapping("/payments/{id}/risk")
    fun risk(@RequestHeader(TENANT) tenant: String, @PathVariable id: String): Map<String, Any?> {
        if (!RiskController.PAYMENT.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "ASSESSMENT_NOT_FOUND", "no assessment")
        return assessments.riskFor(tenant, id)
    }

    /** FD-01: the queue, P1 first, oldest first; open alerts unless a status is asked for. */
    @GetMapping("/fraud/alerts")
    fun list(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) status: String?,
        @RequestParam(required = false) priority: String?,
        @RequestParam(required = false) type: String?,
        @RequestParam(required = false) assignee: String?,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(required = false, defaultValue = "50") limit: Int,
        @RequestParam(required = false) cursor: String?,
    ): Map<String, Any?> {
        val statuses = csv(status).onEach { check(it in Alerts.STATUSES, "status") }.ifEmpty { AlertFilter.OPEN }
        check(priority == null || priority in Alerts.SERVICE_LEVELS, "priority")
        check(type == null || type in Alerts.TYPES, "type")
        check(assignee == null || Alerts.SUBJECT.matches(assignee), "assignee")
        check(merchantId == null || MERCHANT.matches(merchantId), "merchant_id")
        val f = AlertFilter(statuses, priority, type, assignee, instant(from, "from"), instant(to, "to"), merchantId)
        return alerts.list(tenant, f, limit, cursor)
    }

    @PatchMapping("/fraud/alerts/{id}")
    fun update(
        @RequestHeader(TENANT) tenant: String,
        @PathVariable id: String,
        @RequestHeader(name = "Idempotency-Key", required = false) key: String?,
        @RequestHeader(name = "X-FacePal-Actor-Sub", required = false) actor: String?,
        @RequestBody raw: String,
    ): ResponseEntity<String> {
        val who =
            actor?.takeIf { it.isNotBlank() } ?: throw ApiProblem(HttpStatus.FORBIDDEN, "ACTOR_REQUIRED", "an update needs an acting user")
        val k = key?.takeIf { it.length in 1..255 }
            ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED", "every write takes an Idempotency-Key")
        if (!Alerts.ID.matches(id)) throw ApiProblem(HttpStatus.NOT_FOUND, "ALERT_NOT_FOUND", "no such alert")
        val body = read<AlertUpdateBody>(raw)
        val u = AlertUpdate(body.status, body.assignee, body.note, body.caseId)
        return render(alerts.update(tenant, id, u, who, k, IdempotentResponses.fingerprint("fraud-alert:$id", raw)))
    }

    /** FD-09. */
    @GetMapping("/fraud/stats")
    fun stats(
        @RequestHeader(TENANT) tenant: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
    ): Map<String, Any?> = alerts.stats(tenant, instant(from, "from"), instant(to, "to"))

    data class AlertUpdateBody(
        val status: String? = null,
        val assignee: String? = null,
        val note: String? = null,
        @com.fasterxml.jackson.annotation.JsonProperty("case_id") val caseId: String? = null,
    )

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    private fun render(answer: StoredResponse): ResponseEntity<String> {
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    private fun csv(v: String?): List<String> = v?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

    private fun instant(v: String?, field: String): Instant? = v?.let {
        runCatching { Instant.parse(it) }.getOrElse { throw invalid(field) }
    }

    private fun check(ok: Boolean, field: String) {
        if (!ok) throw invalid(field)
    }

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val TENANT = "X-FacePal-Tenant"
        private val MERCHANT = Regex("^[A-Za-z0-9_.:-]{1,64}$")
    }
}

/** The alert service levels, checked every 30 seconds on every pod (ADR-0041). */
@Component
class AlertEscalation(private val alerts: Alerts) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${risk.escalation-interval:30s}")
    fun run() {
        val n = alerts.escalate()
        if (n > 0) log.info("fraud alerts escalated count={}", n)
    }
}
