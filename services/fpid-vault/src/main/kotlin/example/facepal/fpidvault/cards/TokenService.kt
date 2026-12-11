package example.facepal.fpidvault.cards

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.web.client.RestClient

/** The token service's Card (token-v1). */
data class TokenCard(
    @JsonProperty("card_ref") val cardRef: String,
    @JsonProperty("scheme") val scheme: String,
    @JsonProperty("last4") val last4: String,
    @JsonProperty("status") val status: String,
    @JsonProperty("token_expires") val tokenExpires: String? = null,
)

sealed interface Tokenised {
    data class Linked(val card: TokenCard) : Tokenised

    /** The scheme or the token service refused: the problem is passed on as it is. */
    data class Refused(val status: Int, val problem: String) : Tokenised
}

class TokenServiceUnavailable(message: String) : RuntimeException(message)

/** The token service's card operations that the vault uses (token-v1, ADR-0025). */
interface TokenService {
    fun tokenise(tenantId: String, fpid: String, scheme: String, payload: String, idempotencyKey: String): Tokenised

    /** Deletes the card at the token service; true once it is gone (also when it never existed). */
    fun delete(tenantId: String, cardRef: String, idempotencyKey: String): Boolean
}

/** token-v1 over the cell's network (SPIFFE mutual TLS in the mesh). */
class HttpTokenService(private val client: RestClient, private val mapper: ObjectMapper) : TokenService {
    override fun tokenise(tenantId: String, fpid: String, scheme: String, payload: String, idempotencyKey: String): Tokenised = try {
        client
            .post()
            .uri("/internal/v1/cards")
            .header("Idempotency-Key", idempotencyKey)
            .body(mapOf("tenant_id" to tenantId, "fpid" to fpid, "scheme" to scheme, "provisioning_payload" to payload))
            .exchange { _, response ->
                val status = response.statusCode.value()
                val body = response.body.readAllBytes().toString(Charsets.UTF_8)
                when {
                    status == 201 -> Tokenised.Linked(mapper.readValue(body, TokenCard::class.java))
                    status == 400 || status == 422 -> Tokenised.Refused(status, body)
                    else -> throw TokenServiceUnavailable("token service answered $status")
                }
            } ?: throw TokenServiceUnavailable("token service returned no answer")
    } catch (e: TokenServiceUnavailable) {
        throw e
    } catch (e: Exception) {
        throw TokenServiceUnavailable("token service: ${e.javaClass.simpleName}")
    }

    override fun delete(tenantId: String, cardRef: String, idempotencyKey: String): Boolean = try {
        client
            .delete()
            .uri("/internal/v1/cards/{ref}", cardRef)
            .header("X-FacePal-Tenant", tenantId)
            .header("Idempotency-Key", idempotencyKey)
            .exchange { _, response -> response.statusCode.value() == 204 || response.statusCode.value() == 404 } ?: false
    } catch (e: Exception) {
        false
    }
}
