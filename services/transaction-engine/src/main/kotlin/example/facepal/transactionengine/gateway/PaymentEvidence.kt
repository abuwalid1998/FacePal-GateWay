package example.facepal.transactionengine.gateway

import example.facepal.crypto.FieldCipher
import example.facepal.crypto.VaultUnavailable
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** The trust engine's `POST /internal/v1/approval-evidence`. */
data class KeptApprovalRequest(
    val approvalJws: String,
    val payerTenantId: String,
    val requestId: String,
    val merchantTenantId: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val terminalId: String,
    val deviceId: String?,
) {
    override fun toString() = "KeptApprovalRequest(requestId=$requestId)"
}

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

/** Checks a kept approval again; throws when it cannot. */
fun interface ApprovalChecker {
    fun check(request: KeptApprovalRequest): KeptApprovalResult
}

class HttpApprovalChecker(private val client: RestClient) : ApprovalChecker {
    override fun check(request: KeptApprovalRequest): KeptApprovalResult = client
        .post()
        .uri("/internal/v1/approval-evidence")
        .header("Idempotency-Key", "kept-" + UUID.randomUUID())
        .body(request)
        .retrieve()
        .body(KeptApprovalResult::class.java) ?: error("empty answer from the trust engine")
}

/**
 * gateway-v1 `getPaymentEvidence` (TX-06, ADR-0076): the approval the phone signed, checked again
 * at this moment against the device's public key and against the payment as it is stored now, so a
 * change to either shows. The approval itself, its nonce and the account it names stay here.
 */
class PaymentEvidence(
    private val jdbc: JdbcClient,
    private val cipher: FieldCipher,
    private val checker: ApprovalChecker,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private class Kept(val sealed: String?, val attestation: String?, val request: (String) -> KeptApprovalRequest)

    fun read(tenant: String, id: String): Map<String, Any?> {
        val kept = load(tenant, id) ?: throw ApiProblem(HttpStatus.NOT_FOUND, "PAYMENT_NOT_FOUND", "no such payment at this bank")
        val sealed =
            kept.sealed ?: throw ApiProblem(HttpStatus.NOT_FOUND, "EVIDENCE_NOT_KEPT", "this payment is from before approvals were kept")
        val r =
            try {
                checker.check(kept.request(cipher.decrypt(sealed, id)))
            } catch (e: Exception) {
                // The class only: a message could quote the approval.
                log.warn("evidence not checked payment_id={} error={}", id, e.javaClass.simpleName)
                val code = if (e is VaultUnavailable) "EVIDENCE_NOT_READABLE" else "EVIDENCE_CHECK_UNAVAILABLE"
                throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, code, "the approval could not be checked; try again")
            }
        return linkedMapOf(
            "key_id" to r.keyId,
            "device_id" to r.deviceId,
            "signature_valid" to r.signatureValid,
            "differs" to r.differs,
            "attestation" to kept.attestation,
            "challenge" to r.challenge,
            "liveness_evidence_sha256" to r.livenessEvidenceSha256,
            "checked_at" to clock.instant().toString(),
        ).filterValues { it != null }
    }

    private fun load(tenant: String, id: String): Kept? = jdbc
        .sql(
            """
            SELECT p.*, a.approval_enc, a.attestation FROM payments p LEFT JOIN payment_approvals a ON a.payment_id = p.id
            WHERE p.id = :id AND p.tenant_id = :t
            """.trimIndent(),
        ).param("id", id)
        .param("t", tenant)
        .query { rs, _ ->
            val request =
                KeptApprovalRequest(
                    "",
                    rs.getString("tenant_id"),
                    rs.getString("request_id"),
                    rs.getString("merchant_tenant_id"),
                    rs.getString("amount"),
                    rs.getString("currency"),
                    rs.getString("merchant_id"),
                    rs.getString("terminal_id"),
                    rs.getString("device_id"),
                )
            Kept(rs.getString("approval_enc"), rs.getString("attestation")) { request.copy(approvalJws = it) }
        }.optional()
        .orElse(null)
}
