package example.facepal.sdk.core

/**
 * The enrolment attestation tokens the FPID vault verifies (ADR-0020). The binding strings here
 * must match `PlatformAttestation` on the server; contracts/examples/attestation-binding.vectors.json
 * holds shared test vectors.
 */
object AttestationTokens {
    private const val BINDING = "facepal-enrol-v1."

    /** The Play Integrity nonce for key [keyId] attested with [challenge] (the key attestation challenge). */
    fun androidNonce(keyId: String, challenge: ByteArray): String = B64.url(sha256("$BINDING$keyId.${B64.url(challenge)}"))

    /** The `clientDataHash` passed to App Attest for key [keyId]. */
    fun iosClientDataHash(keyId: String): ByteArray = sha256("$BINDING$keyId")

    fun playIntegrity(keyAttestationChain: List<ByteArray>, integrityToken: String): String {
        require(keyAttestationChain.size >= 2) { "a key attestation chain has at least two certificates" }
        val chain = keyAttestationChain.joinToString(",") { quote(B64.std(it)) }
        return B64.url("{\"key_attestation\":[$chain],\"integrity_token\":${quote(integrityToken)}}")
    }

    fun appAttest(appAttestKeyId: ByteArray, attestationObject: ByteArray): String =
        B64.url("{\"key_id\":${quote(B64.std(appAttestKeyId))},\"attestation\":${quote(B64.std(attestationObject))}}")

    /** Sandbox banks in sandbox deployments only; the vault refuses it anywhere else. */
    fun sandbox(keyId: String): String = "sandbox.$keyId"
}

/** An attestation as the enrolment carries it (payment-v1 Attestation). */
data class Attestation(val type: String, val token: String) {
    init {
        require(type in setOf("play_integrity", "app_attest", "sandbox")) { "unknown attestation type" }
        require(token.length <= 16384) { "attestation token too large" }
    }
}
