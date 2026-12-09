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
        data class Ok(val evidence: LivenessEvidence) : Result

        data class Bad(val code: String) : Result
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
        if (e.attestation != "passed") return bad("EVIDENCE_ATTESTATION_FAILED")
        if (e.cameraIntegrity != "real") return bad("EVIDENCE_CAMERA_NOT_REAL")
        if (e.rooted) return bad("EVIDENCE_DEVICE_ROOTED")
        val t = thresholds.forTenant(tenantId)
        return when {
            e.match < t.minMatch -> bad("EVIDENCE_MATCH_LOW")
            e.liveness < t.minLiveness -> bad("EVIDENCE_LIVENESS_LOW")
            e.rppg < t.minRppg -> bad("EVIDENCE_RPPG_LOW")
            e.deepfake > t.maxDeepfake -> bad("EVIDENCE_DEEPFAKE_HIGH")
            else -> Result.Ok(e)
        }
    }

    private companion object {
        val BASE64URL = Regex("^[A-Za-z0-9_-]+$")
    }
}
