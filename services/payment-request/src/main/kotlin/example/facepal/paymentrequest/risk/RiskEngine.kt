package example.facepal.paymentrequest.risk

import example.facepal.kit.ApiProblem
import example.facepal.paymentrequest.trust.CustomerLimits
import example.facepal.paymentrequest.trust.FaceCheckSummary
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.math.BigDecimal
import java.time.Instant

/** risk-v1 `AssessmentRequest`: scores of a check that passed, never a face. */
data class RiskRequest(
    val paymentId: String,
    val tenantId: String,
    val merchantId: String,
    val amount: String,
    val currency: String,
    val channel: String,
    val fpid: String,
    val deviceId: String,
    val stepUp: Boolean,
    val faceCheck: FaceCheckContext,
    /** The customer's own limits (CU-04, ADR-0043); absent, the bank's limits alone apply. */
    val customerLimits: CustomerLimits? = null,
    /** ADR-0079: for the bank's account watchlist; the reference itself never leaves the payment path. */
    val accountFingerprint: String? = null,
)

/**
 * risk-v1 `FaceCheckContext` (ADR-0040): what the trust engine read from the evidence. The risk
 * engine keeps it as the face check record the bank's dashboard reads. Never a face.
 */
data class FaceCheckContext(
    val matchScore: BigDecimal,
    val deepfakeScore: BigDecimal,
    val livenessScore: BigDecimal? = null,
    val rppgScore: BigDecimal? = null,
    val rppgPulse: Boolean? = null,
    val cameraIntegrity: String? = null,
    val attestation: String? = null,
    val rooted: Boolean? = null,
    val modelVersion: String? = null,
    val sdkVersion: String? = null,
    val deviceModel: String? = null,
    val osVersion: String? = null,
    val durationsMs: Map<String, Long>? = null,
    val settingsVersion: Int? = null,
) {
    companion object {
        fun of(fc: FaceCheckSummary) = FaceCheckContext(
            matchScore = fc.match,
            deepfakeScore = fc.deepfake,
            livenessScore = fc.liveness,
            rppgScore = fc.rppg,
            rppgPulse = fc.rppgPulse,
            cameraIntegrity = fc.cameraIntegrity,
            attestation = fc.attestation,
            rooted = fc.rooted,
            modelVersion = fc.modelVersion,
            sdkVersion = fc.sdkVersion,
            deviceModel = fc.deviceModel,
            osVersion = fc.osVersion,
            durationsMs = fc.durationsMs,
            settingsVersion = fc.settingsVersion,
        )
    }
}

/** risk-v1 `Assessment`, the fields the payment path acts on. */
data class RiskAssessment(
    val paymentId: String,
    val tenantId: String,
    val score: Int,
    val band: String,
    val action: String,
    val declineCode: String? = null,
    val holdUntil: Instant? = null,
    val deviceBlockedUntil: Instant? = null,
    val fraudType: String? = null,
    val modelVersion: String,
    val rulesVersion: String,
)

/** risk-v1 `FaceCheckFailure`: a refused face or device check on a proven device (FF-08). */
data class FaceCheckFailure(
    val tenantId: String,
    val deviceId: String,
    val paymentId: String?,
    val code: String,
    /** Set when the trust engine read the evidence before refusing it (ADR-0040). */
    val faceCheck: FaceCheckContext? = null,
)

/** The risk engine in the payer's cell (services/risk-engine, ADR-0023, ADR-0024). */
interface RiskEngine {
    /** Fails closed: no answer is RISK_UNAVAILABLE (503), never an approval. */
    fun score(idempotencyKey: String, request: RiskRequest): RiskAssessment

    fun recordFaceCheckFailure(idempotencyKey: String, failure: FaceCheckFailure)
}

class HttpRiskEngine(private val client: RestClient) : RiskEngine {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun score(idempotencyKey: String, request: RiskRequest): RiskAssessment {
        val answer =
            try {
                client
                    .post()
                    .uri("/internal/v1/risk/assessments")
                    .header("Idempotency-Key", idempotencyKey)
                    .body(request)
                    .exchange { _, response ->
                        if (response.statusCode.value() == 201) response.bodyTo(RiskAssessment::class.java) else null
                    }
            } catch (e: Exception) {
                log.warn("risk engine call failed error={}", e.javaClass.simpleName)
                null
            }
        // Never the risk engine's text: it is not for the phone.
        return answer ?: throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "RISK_UNAVAILABLE", "the payment could not be checked; try again")
    }

    override fun recordFaceCheckFailure(idempotencyKey: String, failure: FaceCheckFailure) {
        client
            .post()
            .uri("/internal/v1/risk/face-check-failures")
            .header("Idempotency-Key", idempotencyKey)
            .body(failure)
            .retrieve()
            .body<Map<String, Any?>>()
    }
}
