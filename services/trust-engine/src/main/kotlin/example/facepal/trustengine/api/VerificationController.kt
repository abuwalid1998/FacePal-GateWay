package example.facepal.trustengine.api

import example.facepal.trustengine.approval.ApprovalVerifier
import example.facepal.trustengine.approval.CustomerLimits
import example.facepal.trustengine.approval.EvidenceJudge
import example.facepal.trustengine.approval.KeptApproval
import example.facepal.trustengine.approval.LivenessEvidence
import example.facepal.trustengine.approval.RecordedPayment
import example.facepal.trustengine.approval.StoredRequest
import example.facepal.trustengine.approval.Verdict
import io.micrometer.core.instrument.MeterRegistry
import jakarta.validation.Valid
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.Size
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.time.Instant

data class RequestSnapshot(
    @field:NotBlank val id: String,
    @field:NotBlank val tenantId: String,
    @field:NotBlank val status: String,
    @field:NotBlank val amount: String,
    @field:NotBlank val currency: String,
    @field:NotBlank val merchantId: String,
    @field:NotBlank val merchantName: String,
    @field:NotBlank val terminalId: String,
    @field:NotBlank val nonce: String,
    val issuedAt: Instant,
    val stepUpRequired: Boolean = false,
)

/** The payment request service asks: is this approval good for this stored request? */
data class VerificationRequest(
    @field:NotBlank val payerTenantId: String,
    @field:Valid val request: RequestSnapshot,
    @field:NotBlank @field:Size(max = 8192) val approvalJws: String,
    @field:NotBlank @field:Size(max = 16384) val livenessEvidence: String,
)

data class FaceCheckSummary(
    val match: BigDecimal,
    val liveness: BigDecimal,
    val rppg: BigDecimal,
    val deepfake: BigDecimal,
    val modelVersion: String,
    val sdkVersion: String,
    val deviceModel: String,
    val osVersion: String,
    // ADR-0040: the rest of the record, so the risk engine can keep the face check.
    val rppgPulse: Boolean,
    val cameraIntegrity: String,
    val attestation: String,
    val rooted: Boolean,
    val durationsMs: Map<String, Long>,
    // ADR-0062: which rollout change the phone held; absent from older SDKs.
    val settingsVersion: Int? = null,
)

data class VerificationResult(
    val result: String,
    val code: String? = null,
    val deviceId: String? = null,
    val keyId: String? = null,
    val fpid: String? = null,
    val sourceAccountRef: String? = null,
    val stepUp: Boolean? = null,
    val faceCheck: FaceCheckSummary? = null,
    /** The customer's own limits from the FPID vault, for the risk engine (ADR-0043). */
    val customerLimits: CustomerLimits? = null,
)

/**
 * Internal API, reached only from the payment request service in the same cell (network policy
 * and SPIFFE identity). A refusal is a normal answer (200 with `result: REFUSED`); errors mean the
 * check could not run and the caller must not treat the approval as verified.
 */
/** The FPID vault asks at enrolment: does this face scan pass the bank's rules? */
data class EvidenceCheckRequest(
    @field:NotBlank val tenantId: String,
    @field:NotBlank @field:Size(max = 16384) val livenessEvidence: String,
)

/** The transaction engine asks when someone opens a payment's evidence (TX-06, ADR-0076). */
data class KeptApprovalRequest(
    @field:NotBlank @field:Size(max = 8192) val approvalJws: String,
    @field:NotBlank val payerTenantId: String,
    @field:NotBlank val requestId: String,
    @field:NotBlank val merchantTenantId: String,
    @field:NotBlank val amount: String,
    @field:NotBlank val currency: String,
    @field:NotBlank val merchantId: String,
    @field:NotBlank val terminalId: String,
    val deviceId: String? = null,
)

/** What the phone signed, without the nonce and the account reference. */
data class SignedChallenge(
    val requestId: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val merchantName: String,
    val terminalId: String,
    val stepUp: Boolean,
    val issuedAt: Instant,
    val signedAt: Instant,
)

data class KeptApprovalResult(
    val signatureValid: Boolean? = null,
    val differs: List<String> = emptyList(),
    val keyId: String? = null,
    val deviceId: String? = null,
    val livenessEvidenceSha256: String? = null,
    val challenge: SignedChallenge? = null,
)

@RestController
class VerificationController(
    private val verifier: ApprovalVerifier,
    private val judge: EvidenceJudge,
    private val kept: KeptApproval,
    private val meters: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @PostMapping("/internal/v1/approval-verifications")
    fun verify(@Valid @RequestBody body: VerificationRequest): VerificationResult {
        val r = body.request
        val stored =
            StoredRequest(
                r.id,
                r.tenantId,
                r.status,
                r.amount,
                r.currency,
                r.merchantId,
                r.merchantName,
                r.terminalId,
                r.nonce,
                r.issuedAt,
                r.stepUpRequired,
            )
        val result =
            when (val v = verifier.verify(body.payerTenantId, stored, body.approvalJws, body.livenessEvidence)) {
                is Verdict.Refused ->
                    VerificationResult(
                        "REFUSED",
                        code = v.code,
                        deviceId = v.deviceId,
                        faceCheck = v.evidence?.let { summary(it, v.rppgPulse ?: false) },
                    )
                is Verdict.Accepted ->
                    VerificationResult(
                        "ACCEPTED",
                        deviceId = v.deviceId,
                        keyId = v.keyId,
                        fpid = v.fpid,
                        sourceAccountRef = v.sourceAccountRef,
                        stepUp = v.stepUp,
                        faceCheck = summary(v.evidence, v.rppgPulse),
                        customerLimits = v.customerLimits,
                    )
            }
        // Never log the JWS, the evidence or the account reference (CLAUDE.md).
        log.info("approval verification request={} result={} code={}", r.id, result.result, result.code ?: "-")
        meters.counter(
            "facepal.trust.verifications",
            "result",
            result.result,
            "code",
            (result.code ?: "OK").substringBefore(':'),
        ).increment()
        return result
    }

    @PostMapping("/internal/v1/approval-evidence")
    fun keptApproval(@Valid @RequestBody b: KeptApprovalRequest): KeptApprovalResult {
        val payment =
            RecordedPayment(b.payerTenantId, b.requestId, b.merchantTenantId, b.amount, b.currency, b.merchantId, b.terminalId, b.deviceId)
        val r = kept.check(b.approvalJws, payment)
        val outcome =
            when (r.signatureValid) {
                null -> "KEY_NOT_FOUND"
                false -> "SIGNATURE_INVALID"
                true -> if (r.differs.isEmpty()) "VALID" else "DIFFERS"
            }
        log.info("kept approval checked request={} result={}", b.requestId, outcome)
        meters.counter("facepal.trust.kept_approvals", "result", outcome).increment()
        val c = r.challenge
        return KeptApprovalResult(
            r.signatureValid,
            r.differs,
            r.keyId,
            c?.deviceId,
            c?.livenessEvidenceSha256,
            c?.let {
                SignedChallenge(
                    it.requestId,
                    it.amount,
                    it.currency,
                    it.merchantId,
                    it.merchantName,
                    it.terminalId,
                    it.stepUp,
                    it.issuedAt,
                    it.signedAt,
                )
            },
        )
    }

    @PostMapping("/internal/v1/evidence-checks")
    fun checkEvidence(@Valid @RequestBody body: EvidenceCheckRequest): VerificationResult {
        val result =
            when (val r = judge.judge(body.livenessEvidence, body.tenantId)) {
                is EvidenceJudge.Result.Bad -> VerificationResult("REFUSED", code = r.code)
                is EvidenceJudge.Result.Ok -> VerificationResult("ACCEPTED", faceCheck = summary(r.evidence, r.rppgPulse))
            }
        log.info("evidence check tenant={} result={} code={}", body.tenantId, result.result, result.code ?: "-")
        meters.counter("facepal.trust.evidence_checks", "result", result.result, "code", result.code ?: "OK").increment()
        return result
    }

    private fun summary(e: LivenessEvidence, rppgPulse: Boolean) = FaceCheckSummary(
        e.match,
        e.liveness,
        e.rppg,
        e.deepfake,
        e.modelVersion,
        e.sdkVersion,
        e.deviceModel,
        e.osVersion,
        rppgPulse,
        e.cameraIntegrity,
        e.attestation,
        e.rooted,
        e.durations,
        e.settingsVersion,
    )
}
