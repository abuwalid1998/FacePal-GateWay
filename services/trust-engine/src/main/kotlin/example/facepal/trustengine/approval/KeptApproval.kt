package example.facepal.trustengine.approval

import example.facepal.crypto.JwsFormatException
import example.facepal.crypto.StrictJws

/** The payment as the transaction engine records it; what a kept approval must say. */
data class RecordedPayment(
    val payerTenantId: String,
    val requestId: String,
    val merchantTenantId: String,
    val amount: String,
    val currency: String,
    val merchantId: String,
    val terminalId: String,
    val deviceId: String?,
)

/**
 * Checks the approval kept with a payment again, for the dashboard's evidence panel (TX-06,
 * ADR-0076). Nothing is decided and no nonce is claimed: the payment happened. The key is read
 * whatever the device's status now, since a revoked phone's old approvals stay valid.
 */
class KeptApproval(private val devices: DeviceDirectory) {
    /**
     * [signatureValid] is null when the key is no longer registered, so nothing can be said.
     * [differs] names signed fields that are not what the payment says. [challenge] is null when
     * the approval cannot be read; its nonce and account reference never leave this class.
     */
    data class Result(
        val signatureValid: Boolean?,
        val differs: List<String> = emptyList(),
        val keyId: String? = null,
        val challenge: Challenge? = null,
    )

    fun check(approvalJws: String, payment: RecordedPayment): Result {
        val jws: StrictJws
        val challenge: Challenge
        try {
            jws = StrictJws.parse(approvalJws, ApprovalVerifier.TYPE, maxLength = 8192)
            challenge = Challenge.parse(jws.payload)
        } catch (e: JwsFormatException) {
            return Result(false)
        } catch (e: FormatException) {
            return Result(false)
        }
        val device = devices.byKeyId(jws.keyId)
        val valid = device?.let { it.tenantId == payment.payerTenantId && it.keyId == jws.keyId && jws.isSignedBy(it.publicKey) }
        return Result(valid, differences(challenge, payment, jws.keyId), jws.keyId, challenge)
    }

    private fun differences(c: Challenge, p: RecordedPayment, headerKid: String) = listOfNotNull(
        "request_id".takeIf { c.requestId != p.requestId },
        "tenant_id".takeIf { c.tenantId != p.merchantTenantId },
        "amount".takeIf { c.amount != p.amount },
        "currency".takeIf { c.currency != p.currency },
        "merchant_id".takeIf { c.merchantId != p.merchantId },
        "terminal_id".takeIf { c.terminalId != p.terminalId },
        "device_id".takeIf { p.deviceId != null && c.deviceId != p.deviceId },
        "key_id".takeIf { c.keyId != headerKid },
    )
}
