package example.facepal.paymentrequest.trust

import org.springframework.web.client.RestClient
import org.springframework.web.client.body
import java.math.BigDecimal
import java.time.Instant

data class RequestSnapshot(
    val id: String,
    val tenantId: String,
    val status: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val merchantName: String,
    val terminalId: String,
    val nonce: String,
    val issuedAt: Instant,
    val stepUpRequired: Boolean,
)

data class VerificationRequest(
    val payerTenantId: String,
    val request: RequestSnapshot,
    val approvalJws: String,
    val livenessEvidence: String,
)

data class FaceCheckSummary(
    val match: BigDecimal,
    val liveness: BigDecimal,
    val rppg: BigDecimal,
    val deepfake: BigDecimal,
    val modelVersion: String,
    val sdkVersion: String,
    val deviceModel: String? = null,
    val osVersion: String? = null,
    // ADR-0040: the rest of the record (scores and context only), passed on to the risk engine.
    val rppgPulse: Boolean? = null,
    val cameraIntegrity: String? = null,
    val attestation: String? = null,
    val rooted: Boolean? = null,
    val durationsMs: Map<String, Long>? = null,
    /** ADR-0062: the rollout version the phone held; absent from older SDKs. */
    val settingsVersion: Int? = null,
)

/** risk-v1 `CustomerLimits`: decimal strings, never floats. */
data class CustomerLimits(val perPayment: String, val perDay: String, val currency: String)

data class VerificationResult(
    val result: String,
    val code: String? = null,
    val deviceId: String? = null,
    val keyId: String? = null,
    val fpid: String? = null,
    val sourceAccountRef: String? = null,
    val stepUp: Boolean? = null,
    val faceCheck: FaceCheckSummary? = null,
    /** The customer's own limits from the FPID vault (ADR-0043), passed to the risk engine as they are. */
    val customerLimits: CustomerLimits? = null,
) {
    val accepted: Boolean get() = result == "ACCEPTED"
}

/** The trust engine in the payer's cell (services/trust-engine). */
fun interface TrustEngine {
    fun verify(idempotencyKey: String, request: VerificationRequest): VerificationResult
}

class HttpTrustEngine(private val client: RestClient) : TrustEngine {
    override fun verify(idempotencyKey: String, request: VerificationRequest): VerificationResult = client
        .post()
        .uri("/internal/v1/approval-verifications")
        .header("Idempotency-Key", idempotencyKey)
        .body(request)
        .retrieve()
        .body<VerificationResult>() ?: error("empty answer from the trust engine")
}
