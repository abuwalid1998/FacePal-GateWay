package example.facepal.trustengine.approval

import java.security.MessageDigest
import java.util.Base64

/**
 * Judges a liveness evidence record (design 4.6): the bytes the phone hashed, attestation
 * passed, a real camera, not rooted, and every score within the bank's thresholds. Used for
 * each approval and for the face scan at enrolment, so the rules live in one place.
 */
class EvidenceJudge(private val thresholds: ThresholdSource) {
    sealed interface Result {
        /** [rppgPulse]: the rPPG quality met the bank's threshold (ADR-0040). */
        data class Ok(val evidence: LivenessEvidence, val rppgPulse: Boolean = true) : Result

        /**
         * [evidence] is set once the record was read and matched what the phone signed, so the
         * risk engine can keep the scores of a failed check (ADR-0040). Never for a malformed one.
         */
        data class Bad(val code: String, val evidence: LivenessEvidence? = null, val rppgPulse: Boolean? = null) : Result
    }

    /** [expectedSha256]: the hash the phone signed; null at enrolment, where nothing is signed yet. */
    fun judge(encoded: String, tenantId: String, expectedSha256: String? = null): Result {
        fun bad(code: String) = Result.Bad(code)
        if (encoded.length > 16384 || !BASE64URL.matches(encoded)) return bad("EVIDENCE_MALFORMED")
        val bytes =
            try {
                Base64.getUrlDecoder().decode(encoded)
            } catch (ex: IllegalArgumentException) {
                return bad("EVIDENCE_MALFORMED")
            }
        if (Base64.getUrlEncoder().withoutPadding().encodeToString(bytes) != encoded) return bad("EVIDENCE_MALFORMED")
        if (expectedSha256 != null) {
            val hash = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
            if (!ApprovalVerifier.constantTimeEquals(hash, expectedSha256)) return bad("EVIDENCE_HASH_MISMATCH")
        }
        val e =
            try {
                LivenessEvidence.parse(bytes)
            } catch (ex: FormatException) {
                return bad("EVIDENCE_MALFORMED")
            }
        val t = thresholds.forTenant(tenantId)
        val pulse = e.rppg >= t.minRppg

        fun refused(code: String) = Result.Bad(code, e, pulse)
        if (e.attestation != "passed") return refused("EVIDENCE_ATTESTATION_FAILED")
        if (e.cameraIntegrity != "real") return refused("EVIDENCE_CAMERA_NOT_REAL")
        if (e.rooted) return refused("EVIDENCE_DEVICE_ROOTED")
        return when {
            e.match < t.minMatch -> refused("EVIDENCE_MATCH_LOW")
            e.liveness < t.minLiveness -> refused("EVIDENCE_LIVENESS_LOW")
            !pulse -> refused("EVIDENCE_RPPG_LOW")
            e.deepfake > t.maxDeepfake -> refused("EVIDENCE_DEEPFAKE_HIGH")
            else -> Result.Ok(e, pulse)
        }
    }

    private companion object {
        val BASE64URL = Regex("^[A-Za-z0-9_-]+$")
    }
}
