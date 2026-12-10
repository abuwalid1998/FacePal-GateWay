package example.facepal.fpidvault.enrolment

import example.facepal.fpidvault.tenants.Tenant

/** The platform's proof that the key lives in real, unmodified hardware (customer journey A.4). */
sealed interface AttestationResult {
    /** [keyStorage] is where the attestation proves the key lives; null when it proves nothing about it (sandbox). */
    data class Passed(val type: String, val keyStorage: String?) : AttestationResult

    data class Refused(val code: String, val detail: String) : AttestationResult
}

/** Implemented by `crypto.PlatformAttestation` (ADR-0015, ADR-0020). */
fun interface AttestationVerifier {
    /** [keyId] is the RFC 7638 thumbprint of the key the attestation must vouch for. */
    fun verify(type: String, token: String, keyId: String, tenant: Tenant): AttestationResult
}
