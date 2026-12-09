package example.facepal.transactionengine.payments

import example.facepal.transactionengine.state.State

/** payment-v1 `Payment`, with the POS result and plain words for the customer. */
object Views {
    fun payment(p: Payment): Map<String, Any?> = linkedMapOf(
        "id" to p.id,
        "request_id" to p.requestId,
        "tenant_id" to p.tenantId,
        "status" to p.status.name,
        "merchant_id" to p.merchantId,
        "terminal_id" to p.terminalId,
        "amount" to p.amount,
        "currency" to p.currency,
        "order_reference" to p.orderReference,
        "end_to_end_id" to p.endToEndId,
        "reason_code" to p.reasonCode,
        "customer_message" to customerMessage(p),
        "pos_result" to posResult(p.status),
        "created_at" to p.createdAt.toString(),
        "updated_at" to p.updatedAt.toString(),
    ).filterValues { it != null }

    fun posResult(s: State): String = when (s) {
        State.CREATED -> "WAITING"
        State.AUTHORISED, State.HELD, State.SUBMITTED, State.SENT, State.UNKNOWN -> "PENDING"
        State.CREDITED, State.FINAL, State.REFUNDED -> "APPROVED"
        State.DECLINED, State.REJECTED -> "DECLINED"
        State.EXPIRED -> "EXPIRED"
        State.CANCELLED -> "CANCELLED"
    }

    /** Customer journey, "When something goes wrong". Never names an account. */
    private fun customerMessage(p: Payment): String? = when (p.status) {
        State.CREDITED, State.FINAL -> "Paid."
        State.UNKNOWN -> "Your bank is confirming the payment. You will get a notice; you will not be charged twice."
        State.REJECTED -> "The merchant's bank did not accept the payment. Your bank releases the money."
        State.DECLINED ->
            when (p.reasonCode) {
                "AM04" -> "Not enough money in the account. Pick another account or pay another way."
                "AM14" -> "This is over your daily limit."
                "AC06" -> "Your bank could not use this account. Please contact your bank."
                "STEP_UP_REQUIRED" -> "This amount needs your bank app PIN. Try again and confirm with the PIN."
                "BANK_TIMEOUT" -> "Your bank did not answer. Nothing was taken; please try again."
                else -> "Your bank declined the payment."
            }
        else -> null
    }
}
