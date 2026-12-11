package example.facepal.transactionengine.bank

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.web.client.RestClient

/** What a card instruction needs beyond a bank instruction: the merchant and the acquirer. */
data class CardContext(
    val payerTenantId: String,
    val merchantId: String,
    val merchantName: String,
    val acquirerTenantId: String,
    val terminalId: String,
)

/**
 * The card rail as a bean of its own type, so it never stands in where a bank is injected.
 * Payments from a linked card (a ctr_ source) go to [connector].
 */
class CardRail(val connector: BankConnector)

/**
 * The token service (stage T, ADR-0025, 4(b)), which answers like a bank. SENT when the
 * merchant's acquirer approved the authorisation (CREDITED follows on
 * `/internal/v1/card-results`), DECLINED with `CARD_DECLINED:<ISO 8583 code>` and the like, and
 * 503 when nothing is known, which the engine treats as an unanswered bank.
 */
class TokenServiceRail(private val client: RestClient) : BankConnector {
    private data class CardInstruction(
        @JsonProperty("payment_id") val paymentId: String,
        @JsonProperty("end_to_end_id") val endToEndId: String,
        @JsonProperty("card_ref") val cardRef: String,
        @JsonProperty("payer_tenant_id") val payerTenantId: String,
        @JsonProperty("merchant") val merchant: Map<String, String>,
        @JsonProperty("amount") val amount: String,
        @JsonProperty("currency") val currency: String,
    )

    override fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer {
        val c = instruction.card ?: error("a card instruction needs its card context")
        val body =
            CardInstruction(
                instruction.paymentId,
                instruction.endToEndId,
                instruction.debtorAccountRef ?: error("a card instruction needs its card reference"),
                c.payerTenantId,
                mapOf(
                    "id" to c.merchantId,
                    "name" to c.merchantName.take(70),
                    "acquirer_tenant_id" to c.acquirerTenantId,
                    "terminal_id" to c.terminalId,
                ),
                instruction.amount,
                instruction.currency,
            )
        return call("/internal/v1/card-instructions", body, idempotencyKey) { status ->
            // The token service refused the instruction itself; nothing reached the acquirer.
            if (status == 400) BankAnswer("DECLINED", "CARD_INSTRUCTION_INVALID") else null
        }
    }

    override fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        call("/internal/v1/card-instructions/$paymentId/status-requests", null, idempotencyKey) { status ->
            if (status == 404) BankAnswer("UNKNOWN_INSTRUCTION") else null
        }

    override fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        call("/internal/v1/card-instructions/$paymentId/cancellations", null, idempotencyKey) { status ->
            if (status == 404) BankAnswer("UNKNOWN_INSTRUCTION") else null
        }

    private fun call(path: String, body: Any?, key: String, refusal: (Int) -> BankAnswer?): BankAnswer = try {
        val spec = client.post().uri(path).header("Idempotency-Key", key)
        if (body != null) spec.body(body)
        spec.exchange { _, response ->
            val status = response.statusCode.value()
            when {
                status == 200 || status == 202 -> response.bodyTo(BankAnswer::class.java)
                else -> refusal(status)
            } ?: throw BankUnavailable("token service answered $status")
        } ?: throw BankUnavailable("token service returned no answer")
    } catch (e: BankUnavailable) {
        throw e
    } catch (e: Exception) {
        throw BankUnavailable("token service: ${e.javaClass.simpleName}")
    }
}
