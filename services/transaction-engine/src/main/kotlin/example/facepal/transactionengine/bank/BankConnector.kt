package example.facepal.transactionengine.bank

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.web.client.RestClient

/**
 * A verified instruction for a bank (design 4.5 rule 5: only the bank moves money). A payment
 * names the payer's account token and the merchant's account. A refund (ADR-0017) names only the
 * original transfer: the merchant's bank sends the money back to the account it came from, so
 * FacePal needs no account for either side.
 */
data class BankInstruction(
    @JsonProperty("payment_id") val paymentId: String,
    @JsonProperty("end_to_end_id") val endToEndId: String,
    @JsonProperty("debtor_account_ref") val debtorAccountRef: String? = null,
    @JsonProperty("creditor_iban") val creditorIban: String? = null,
    @JsonProperty("creditor_bic") val creditorBic: String? = null,
    @JsonProperty("creditor_name") val creditorName: String? = null,
    @JsonProperty("amount") val amount: String,
    @JsonProperty("currency") val currency: String,
    @JsonProperty("step_up_confirmed") val stepUpConfirmed: Boolean,
    @JsonProperty("callback_url") val callbackUrl: String,
    @JsonProperty("original_end_to_end_id") val originalEndToEndId: String? = null,
    /** Set for the card rail only (ADR-0025); never sent to a bank. */
    @get:JsonIgnore val card: CardContext? = null,
)

/**
 * What the bank says. Instruction: SENT, DECLINED or STEP_UP_REQUIRED. Status inquiry (pacs.028):
 * SENT (still no pacs.002), CREDITED or REJECTED. Cancellation: CANCELLED (nothing held, and
 * the instruction can no longer be executed) or the instruction's current status. Recall
 * (camt.056, ADR-0047): SENT (no camt.029 yet), ACCEPTED, REJECTED or DECLINED, with the reason.
 */
data class BankAnswer(@JsonProperty("status") val status: String, @JsonProperty("reason_code") val reasonCode: String? = null)

/** The bank did not answer in time or answered 5xx: nothing is known, ask again later. */
class BankUnavailable(message: String) : RuntimeException(message)

/** One ISO 20022 message as the bank exchanged it; [rawXml] is what crossed the wire (TX-05). */
data class BankMessage(
    @JsonProperty("type") val type: String,
    @JsonProperty("direction") val direction: String,
    @JsonProperty("timestamp") val timestamp: String,
    @JsonProperty("status_code") val statusCode: String? = null,
    @JsonProperty("raw_xml") val rawXml: String,
)

data class BankMessages(@JsonProperty("messages") val messages: List<BankMessage> = emptyList())

/** The bank's orchestrator does not list its messages (ADR-0075). */
class MessagesNotOffered : RuntimeException("the bank does not list its messages")

interface BankConnector {
    fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer

    fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer

    fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer

    /**
     * Asks the payer's bank to recall a credited transfer (ADR-0047). Asked again with the same key
     * until the answer is final. A rail that cannot recall declines it, as a connector does.
     */
    fun recall(tenantId: String, paymentId: String, originalEndToEndId: String, reasonCode: String, idempotencyKey: String): BankAnswer =
        BankAnswer("DECLINED", "NARR")

    /**
     * The payment's ISO 20022 messages, oldest first (TX-05, ADR-0075); null when the bank never saw
     * the payment. Asked each time and never stored: they name accounts and people.
     */
    fun messages(tenantId: String, paymentId: String): List<BankMessage>? = throw MessagesNotOffered()
}

/**
 * Temporary connector (L.6): speaks the bank simulator's JSON API (sim/README.md). The real
 * connector, with signed ISO 20022 instructions per bank, replaces it in stage O. One simulator
 * plays every sandbox bank, so [tenantId] does not change the address.
 */
class SimBankConnector(private val client: RestClient) : BankConnector {
    override fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer =
        post("/v1/instructions", instruction, idempotencyKey)

    override fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        post("/v1/instructions/$paymentId/status-requests", emptyMap<String, String>(), idempotencyKey)

    override fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        post("/v1/instructions/$paymentId/cancellations", emptyMap<String, String>(), idempotencyKey)

    override fun recall(tenantId: String, paymentId: String, originalEndToEndId: String, reasonCode: String, idempotencyKey: String) = post(
        "/v1/instructions/$paymentId/recalls",
        mapOf("original_end_to_end_id" to originalEndToEndId, "reason_code" to reasonCode),
        idempotencyKey,
    )

    override fun messages(tenantId: String, paymentId: String): List<BankMessage>? = try {
        client.get().uri("/v1/instructions/{id}/messages", paymentId).exchange { _, response ->
            when (val code = response.statusCode.value()) {
                200 -> response.bodyTo(BankMessages::class.java)?.messages ?: throw BankUnavailable("empty answer")
                404 -> null
                else -> throw BankUnavailable("bank answered $code")
            }
        }
    } catch (e: BankUnavailable) {
        throw e
    } catch (e: Exception) {
        throw BankUnavailable("bank call failed: ${e.javaClass.simpleName}")
    }

    private fun post(path: String, body: Any, key: String): BankAnswer = try {
        client
            .post()
            .uri(path)
            .header("Idempotency-Key", key)
            .body(body)
            .exchange { _, response ->
                val code = response.statusCode.value()
                when {
                    code in 200..299 -> response.bodyTo(BankAnswer::class.java) ?: throw BankUnavailable("empty answer")
                    code == 404 -> BankAnswer("UNKNOWN_INSTRUCTION")
                    // 4xx other than 404 is a bug on our side; do not guess an outcome.
                    else -> throw BankUnavailable("bank answered $code")
                }
            }!!
    } catch (e: BankUnavailable) {
        throw e
    } catch (e: Exception) {
        throw BankUnavailable("bank call failed: ${e.javaClass.simpleName}")
    }
}
