package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.AccountFingerprint
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.riskengine.policy.RulePolicies
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/**
 * risk-v1 (contracts/openapi/risk-v1.yaml). Internal: only the payment request service in the
 * same cell reaches it (network policy, SPIFFE). Never logs the FPID, the device or the amount.
 */
@RestController
class RiskController(private val assessments: Assessments, private val policies: RulePolicies, mapper: ObjectMapper) {
    private val strict = mapper.copy()
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(DeserializationFeature.FAIL_ON_MISSING_CREATOR_PROPERTIES)

    @PostMapping("/internal/v1/risk/assessments")
    fun assess(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<String> {
        val b = read<AssessmentRequest>(raw)
        check(PAYMENT.matches(b.paymentId), "payment_id")
        check(b.merchantId.length in 1..40, "merchant_id")
        check(AMOUNT.matches(b.amount) && b.amount != "0.00", "amount")
        check(CURRENCY.matches(b.currency), "currency")
        check(b.channel in CHANNELS, "channel")
        check(FPID.matches(b.fpid), "fpid")
        check(DEVICE.matches(b.deviceId), "device_id")
        check(b.faceCheck.valid(), "face_check")
        check(
            b.customerLimits?.let {
                AMOUNT.matches(it.perPayment) && AMOUNT.matches(it.perDay) && CURRENCY.matches(it.currency)
            } ?: true,
            "customer_limits",
        )
        check(b.accountFingerprint?.let(AccountFingerprint::isOne) ?: true, "account_fingerprint")
        return render(assessments.assess(key, b, IdempotentResponses.fingerprint("assessment", raw)))
    }

    @GetMapping("/internal/v1/risk/assessments/{paymentId}")
    fun latest(@PathVariable paymentId: String): Map<String, Any?> {
        if (!PAYMENT.matches(paymentId)) throw ApiProblem(HttpStatus.NOT_FOUND, "ASSESSMENT_NOT_FOUND", "no assessment for this payment")
        return assessments.latest(paymentId)
    }

    /** getBankLimits: what the bank's payments may be at most now, for the vault's ceiling (CU-04, ADR-0079). */
    @GetMapping("/internal/v1/risk/limits")
    fun limits(@RequestHeader("X-FacePal-Tenant") tenant: String): Map<String, Any?> {
        val policy = policies.of(tenant) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_UNKNOWN", "no such bank")
        return mapOf(
            "limits" to policy.limits.toSortedMap().mapValues { (_, l) ->
                mapOf("max_payment" to l.maxPayment.setScale(2).toPlainString(), "max_daily" to l.maxDaily.setScale(2).toPlainString())
            },
        )
    }

    @PostMapping("/internal/v1/risk/face-check-failures")
    fun failure(@RequestHeader("Idempotency-Key") key: String, @RequestBody raw: String): ResponseEntity<String> {
        val b = read<FaceCheckFailure>(raw)
        check(DEVICE.matches(b.deviceId), "device_id")
        check(b.paymentId == null || PAYMENT.matches(b.paymentId), "payment_id")
        check(b.code.length in 1..80, "code")
        check(b.faceCheck?.valid() ?: true, "face_check")
        return render(assessments.recordFailure(key, b, IdempotentResponses.fingerprint("face-check-failure", raw)))
    }

    private inline fun <reified T> read(raw: String): T = try {
        strict.readValue(raw)
    } catch (e: Exception) {
        throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "request body does not follow the contract")
    }

    private fun check(ok: Boolean, field: String) {
        if (!ok) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")
    }

    private fun render(answer: StoredResponse): ResponseEntity<String> {
        val type = if (answer.status >= 400) MediaType.APPLICATION_PROBLEM_JSON else MediaType.APPLICATION_JSON
        return ResponseEntity.status(answer.status).contentType(type).body(answer.body)
    }

    companion object {
        val PAYMENT = Regex("^pay_[0-9A-HJKMNP-TV-Z]{26}$")
        val FPID = Regex("^fp_[0-9A-Za-z_]{1,64}$")
        val DEVICE = Regex("^dev_[0-9A-Za-z_]{1,64}$")
        val AMOUNT = Regex("^(0|[1-9][0-9]{0,11})\\.[0-9]{2}$")
        val CURRENCY = Regex("^[A-Z]{3}$")
        val CHANNELS = setOf("pos_nfc_qr", "pos_push", "online")
    }
}
