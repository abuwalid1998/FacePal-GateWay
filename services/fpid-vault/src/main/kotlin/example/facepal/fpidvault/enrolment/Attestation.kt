package example.facepal.fpidvault.enrolment

import example.facepal.fpidvault.tenants.Tenant
import java.security.MessageDigest

/** The platform's proof that the key lives in real, unmodified hardware (customer journey A.4). */
sealed interface AttestationResult {
    data class Passed(val type: String) : AttestationResult

    data class Refused(val code: String, val detail: String) : AttestationResult
}

fun interface AttestationVerifier {
    /** [keyId] is the RFC 7638 thumbprint of the key the attestation must vouch for. */
    fun verify(type: String, token: String, keyId: String, tenant: Tenant): AttestationResult
}

/**
 * Stage K verifier. `sandbox` attestations are accepted for synthetic banks only and must name
 * the key: the token is "sandbox." followed by the key's thumbprint, so a stub cannot be reused
 * for another key. Play Integrity and App Attest are verified from stage P (ADR-0015); until
 * then they are refused rather than trusted.
 */
class SandboxOnlyAttestation : AttestationVerifier {
    override fun verify(type: String, token: String, keyId: String, tenant: Tenant): AttestationResult = when (type) {
        "sandbox" ->
            when {
                !tenant.synthetic -> AttestationResult.Refused(
                    "ATTESTATION_NOT_ALLOWED",
                    "sandbox attestation is for sandbox banks only",
                )
                !MessageDigest.isEqual(token.toByteArray(), "sandbox.$keyId".toByteArray()) ->
                    AttestationResult.Refused("ATTESTATION_FAILED", "the attestation does not vouch for this key")
                else -> AttestationResult.Passed(type)
            }
        "play_integrity", "app_attest" ->
            AttestationResult.Refused("ATTESTATION_UNSUPPORTED", "$type attestation is verified from stage P")
        else -> AttestationResult.Refused("ATTESTATION_FAILED", "unknown attestation type")
    }
}
