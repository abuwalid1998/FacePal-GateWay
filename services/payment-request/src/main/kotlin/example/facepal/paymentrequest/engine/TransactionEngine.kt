package example.facepal.paymentrequest.engine

import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.web.client.RestClient

/** What the transaction engine needs to run an authorised payment (ADR-0016). */
data class Handoff(
    val paymentId: String,
    val requestId: String,
    val payerTenantId: String,
    val merchantTenantId: String,
    val merchantId: String,
    val terminalId: String,
    val orderReference: String?,
    val amount: String,
    val currency: String,
    val sourceAccountRef: String,
    val deviceId: String?,
    val stepUpConfirmed: Boolean,
    /** The risk engine's verdict (stage S): APPROVE runs, HOLD waits for the bank, DECLINE is recorded. */
    val risk: RiskVerdict? = null,
    /** pos_nfc_qr, pos_push or online, for the channel reports (RP-07, ADR-0050). */
    val channel: String? = null,
    /** The signed approval and the attestation verdict, which the engine keeps encrypted (TX-06, ADR-0076). */
    val approval: ApprovalProof? = null,
)

/** Never logged: [approvalJws] names the payer's account. */
data class ApprovalProof(val approvalJws: String, val attestation: String) {
    override fun toString() = "ApprovalProof(attestation=$attestation)"
}

/** The part of the risk assessment the engine keeps: scores, never features. */
data class RiskVerdict(
    val score: Int,
    val band: String,
    val action: String,
    val modelVersion: String,
    val holdUntil: java.time.Instant? = null,
    val declineCode: String? = null,
)

/**
 * The transaction engine in the payer's cell. The hand-over runs inside the approval's
 * transaction: if the engine does not take the payment, the approval is not recorded and the
 * phone may send it again. The engine takes each request once (Idempotency-Key = request ID).
 */
fun interface TransactionEngine {
    fun handOver(h: Handoff)
}

class HttpTransactionEngine(private val client: RestClient) : TransactionEngine {
    override fun handOver(h: Handoff) {
        val code =
            try {
                client
                    .post()
                    .uri("/internal/v1/payments")
                    .header("Idempotency-Key", h.requestId)
                    .body(h)
                    .exchange { _, response -> response.statusCode.value() }
            } catch (e: Exception) {
                null
            }
        if (code != 202) {
            // Never the engine's text: it is not for the phone.
            throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "ENGINE_UNAVAILABLE", "the payment could not be started; try again")
        }
    }
}
