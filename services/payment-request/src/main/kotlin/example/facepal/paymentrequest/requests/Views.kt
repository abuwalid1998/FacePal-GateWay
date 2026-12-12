package example.facepal.paymentrequest.requests

import example.facepal.paymentrequest.links.QrPayloadFormat
import example.facepal.paymentrequest.links.SignedLink

/** Response bodies, field for field as contracts/openapi/payment-v1.yaml names them. */
object Views {
    private fun merchant(r: Row) = linkedMapOf<String, Any?>(
        "id" to r.merchantId,
        "name" to r.merchantName,
        "city" to r.merchantCity,
        "category_code" to r.categoryCode,
    )
        .filterValues { it != null }

    /** PaymentRequest: for the POS or merchant that created it. */
    fun request(r: Row, qr: QrPayloadFormat): Map<String, Any?> {
        val link = SignedLink(r.linkUrl, r.linkJws)
        return linkedMapOf<String, Any?>(
            "id" to r.id,
            "payment_id" to r.paymentId,
            "status" to r.status,
            "merchant" to merchant(r),
            "terminal_id" to r.terminalId,
            "amount" to r.amount,
            "currency" to r.currency,
            "order_reference" to r.orderReference,
            "link" to mapOf("url" to link.url, "jws" to link.jws),
            "qr_payload" to qr.payload(link),
            "ndef_uri" to link.url,
            "expires_at" to r.expiresAt.toString(),
            "created_at" to r.createdAt.toString(),
        ).filterValues { it != null }
    }

    /** PayerPaymentRequest: what the phone shows and signs. */
    fun payer(r: Row): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to r.id,
        "tenant_id" to r.tenantId,
        "merchant" to merchant(r),
        "terminal_id" to r.terminalId,
        "amount" to r.amount,
        "currency" to r.currency,
        "order_reference" to r.orderReference,
        "nonce" to r.nonce,
        "issued_at" to r.issuedAt.toString(),
        "expires_at" to r.expiresAt.toString(),
        "status" to r.status,
        // Medium risk: the phone asks for a second look and signs step_up (ADR-0024).
        "step_up_required" to (if (r.stepUpRequired) true else null),
    ).filterValues { it != null }

    /** Payment: the state as this service knows it until the transaction engine takes over (stage L). */
    fun payment(r: Row): Map<String, Any?> = linkedMapOf<String, Any?>(
        "id" to r.paymentId,
        "request_id" to r.id,
        "tenant_id" to r.tenantId,
        "status" to r.status,
        "merchant_id" to r.merchantId,
        "terminal_id" to r.terminalId,
        "amount" to r.amount,
        "currency" to r.currency,
        "order_reference" to r.orderReference,
        "reason_code" to r.reasonCode,
        "customer_message" to customerMessage(r.status, r.reasonCode),
        "pos_result" to posResult(r.status),
        "created_at" to r.createdAt.toString(),
        "updated_at" to r.updatedAt.toString(),
    ).filterValues { it != null }

    private fun posResult(status: String) = when (status) {
        "CREATED" -> "WAITING"
        "CANCELLED" -> "CANCELLED"
        "EXPIRED" -> "EXPIRED"
        "DECLINED" -> "DECLINED"
        else -> "PENDING"
    }

    // Plain words (customer journey, "When something goes wrong").
    private fun customerMessage(status: String, reason: String?) = when (status) {
        "EXPIRED" -> "This payment request has expired. Ask the cashier to start again."
        "CANCELLED" -> "The shop cancelled this payment. No money was taken."
        "DECLINED" -> reason?.let { refusalDetail(it) }
        else -> null
    }

    fun refusalDetail(code: String): String = when {
        code == "EXPIRED" -> "The payment request has expired. Ask the cashier to start again."
        code == "REPLAY" || code == "REQUEST_NOT_PENDING" -> "This payment has already been answered."
        code.startsWith("EVIDENCE_") -> "The face check did not pass. Please look at the camera again."
        code == "DEVICE_REVOKED" -> "FacePal is switched off on this phone. Contact your bank."
        // ADR-0043: the bank blocked FacePal, or asked the customer to enrol their face again.
        code == "FACEPAL_BLOCKED" -> "Your bank has paused FacePal for you. Please contact your bank."
        code == "REENROLMENT_REQUIRED" -> "Your bank asks you to set up FacePal again. Open your bank's app to do it."
        // Risk decisions (ADR-0024): plain words, never a score or a rule.
        code == "STEP_UP_REQUIRED" -> "Please look at the camera once more to confirm this payment."
        code == "RISK_CRITICAL" -> "Your bank stopped this payment to protect you. Please contact your bank."
        code == "LIMIT_EXCEEDED" -> "This is over your FacePal limit. Pay another way or ask your bank."
        code == "DEVICE_BLOCKED" -> "FacePal is paused on this phone for your safety. Please contact your bank."
        else -> "The approval could not be verified. No money was taken."
    }
}
