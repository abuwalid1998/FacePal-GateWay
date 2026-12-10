package example.facepal.sdk.core

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import java.time.format.DateTimeFormatter

/** What getPaymentRequest returns (payment-v1 PayerPaymentRequest): what the phone shows and signs. */
data class PayerRequest(
    val id: String,
    val tenantId: String,
    val merchantId: String,
    val merchantName: String,
    val merchantCity: String?,
    val terminalId: String,
    val money: Money,
    val nonce: String,
    val issuedAt: String,
    val expiresAt: Instant,
    val status: String,
    val orderReference: String?,
    /** Medium risk (design 4.7): the approval must answer a stricter face check. Absent before stage S. */
    val stepUpRequired: Boolean = false,
) {
    companion object {
        private val NONCE = Regex("^[A-Za-z0-9_-]{22}$")

        fun parse(json: String): PayerRequest {
            val o = JSON.parseToJsonElement(json).jsonObject
            val m = o["merchant"] as? JsonObject ?: throw IllegalArgumentException("no merchant")
            val nonce = o.str("nonce") ?: ""
            require(NONCE.matches(nonce)) { "nonce is not 128 bits of base64url" }
            val issued = o.str("issued_at") ?: throw IllegalArgumentException("no issued_at")
            Instant.parse(issued)
            return PayerRequest(
                id = o.str("id")?.takeIf { LinkVerifier.REQUEST_ID.matches(it) } ?: throw IllegalArgumentException("bad id"),
                tenantId = o.str("tenant_id") ?: throw IllegalArgumentException("no tenant"),
                merchantId = m.str("id") ?: throw IllegalArgumentException("no merchant id"),
                merchantName = m.str("name") ?: throw IllegalArgumentException("no merchant name"),
                merchantCity = m.str("city"),
                terminalId = o.str("terminal_id") ?: throw IllegalArgumentException("no terminal"),
                money = Money(o.str("amount") ?: "", o.str("currency") ?: ""),
                nonce = nonce,
                issuedAt = issued,
                expiresAt = Instant.parse(o.str("expires_at") ?: throw IllegalArgumentException("no expires_at")),
                status = o.str("status") ?: throw IllegalArgumentException("no status"),
                orderReference = o.str("order_reference"),
                stepUpRequired = o.bool("step_up_required") ?: false,
            )
        }
    }

    /**
     * A request from the API must say what the signed link said. A mismatch means the link or the
     * answer was tampered with; the phone shows nothing and signs nothing.
     */
    fun matches(link: VerifiedLink): Boolean = id == link.requestId &&
        tenantId == link.tenantId &&
        merchantId == link.merchantId &&
        terminalId == link.terminalId &&
        money == link.money
}

/** The challenge the phone signs (contracts/challenge.schema.json), in the schema's field order. */
object Challenge {
    const val TYPE = "facepal-approval+jws"

    fun payload(
        request: PayerRequest,
        sourceAccountRef: String,
        deviceId: String,
        keyId: String,
        evidence: EvidenceRecord,
        signedAt: Instant,
        stepUp: Boolean,
    ): String {
        require(sourceAccountRef.length in 1..64) { "source account reference is 1 to 64 characters" }
        require(DEVICE_ID.matches(deviceId)) { "device ID is dev_ + 26 characters" }
        return buildString {
            append("{\"ver\":1")
            append(",\"request_id\":").append(quote(request.id))
            append(",\"tenant_id\":").append(quote(request.tenantId))
            append(",\"amount\":").append(quote(request.money.amount))
            append(",\"currency\":").append(quote(request.money.currency))
            append(",\"merchant_id\":").append(quote(request.merchantId))
            append(",\"merchant_name\":").append(quote(request.merchantName))
            append(",\"terminal_id\":").append(quote(request.terminalId))
            append(",\"source_account_ref\":").append(quote(sourceAccountRef))
            append(",\"nonce\":").append(quote(request.nonce))
            append(",\"issued_at\":").append(quote(request.issuedAt))
            append(
                ",\"signed_at\":",
            ).append(quote(DateTimeFormatter.ISO_INSTANT.format(signedAt.truncatedTo(java.time.temporal.ChronoUnit.SECONDS))))
            append(",\"device_id\":").append(quote(deviceId))
            append(",\"key_id\":").append(quote(keyId))
            append(",\"liveness_evidence_sha256\":").append(quote(evidence.sha256))
            if (stepUp) append(",\"step_up\":true")
            append('}')
        }
    }

    val DEVICE_ID = Regex("^dev_[0-9A-HJKMNP-TV-Z]{26}$")
}
