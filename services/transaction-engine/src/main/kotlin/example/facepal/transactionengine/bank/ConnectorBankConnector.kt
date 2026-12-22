package example.facepal.transactionengine.bank

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import example.facepal.crypto.JwsSigner
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse
import java.io.File
import java.net.URI
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.util.Base64

/**
 * Where each bank's connector listens (ADR-0019): `connector.url` in the bank's tenant file,
 * overridden per bank by `overrides` (CONNECTOR_URLS="sbka=https://...,sbkb=https://..."), which
 * the end-to-end run uses for connectors on local ports. Only https: instructions travel over
 * mutual TLS.
 */
class ConnectorDirectory(private val urls: Map<String, URI>) {
    fun url(tenantId: String): URI = urls[tenantId] ?: throw BankUnavailable("no connector configured for the bank")

    companion object {
        fun load(tenantsDir: String, overrides: String): ConnectorDirectory {
            val yaml = YAMLMapper()
            val fromFiles =
                (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                    .mapNotNull { f ->
                        val t = yaml.readTree(f)
                        t.path("connector").path("url").takeIf { it.isTextual }?.let { t.path("id").asText() to it.asText() }
                    }.toMap()
            val fromEnv =
                overrides
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .associate { e ->
                        val (id, url) = e.split('=', limit = 2).also { require(it.size == 2) { "CONNECTOR_URLS: bank=url pairs" } }
                        id.trim() to url.trim()
                    }
            return ConnectorDirectory(
                (fromFiles + fromEnv).mapValues { (id, raw) ->
                    val u = URI(raw.trimEnd('/'))
                    require(u.scheme == "https" && !u.host.isNullOrEmpty() && u.userInfo == null) {
                        "connector for $id must be an https URL"
                    }
                    u
                },
            )
        }
    }
}

/**
 * The bank connector (stage O, ADR-0019): each call is a signed instruction, an ES256 JWT
 * (contracts/connector/instruction-claims.schema.json) made with FacePal's instruction key in the
 * HSM, posted over mutual TLS to the instructed bank's connector. Every call gets a new `jti`;
 * retries keep the engine's idempotency key, which the bank's orchestrator deduplicates on.
 * Answers keep [SimBankConnector]'s meaning: 404 is an unknown instruction, anything else that is
 * not 2xx says nothing about the money, so the caller asks again later.
 */
class ConnectorBankConnector(
    private val signer: () -> JwsSigner,
    private val connectors: ConnectorDirectory,
    private val client: RestClient,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    private val lifetime: Duration = Duration.ofMinutes(2),
) : BankConnector {
    private val random = SecureRandom()

    init {
        require(lifetime <= Duration.ofMinutes(5)) { "connectors refuse instructions living longer than 5 minutes" }
    }

    override fun instruct(tenantId: String, instruction: BankInstruction, idempotencyKey: String): BankAnswer {
        val claims = linkedMapOf<String, Any>(
            "end_to_end_id" to instruction.endToEndId,
            "amount" to instruction.amount,
            "currency" to instruction.currency,
        )
        if (instruction.originalEndToEndId != null) {
            // A refund (ADR-0017): the merchant's bank finds both accounts from the original transfer.
            claims["original_end_to_end_id"] = instruction.originalEndToEndId
        } else {
            claims["fpid_bank_ref"] =
                instruction.debtorAccountRef ?: throw IllegalArgumentException("a payment names the payer's account token")
            claims["merchant_iban"] = instruction.creditorIban ?: throw IllegalArgumentException("a payment names the merchant's account")
            claims["merchant_bic"] = instruction.creditorBic ?: throw IllegalArgumentException("a payment names the merchant's bank")
            claims["merchant_name"] = instruction.creditorName ?: throw IllegalArgumentException("a payment names the merchant")
            claims["step_up_confirmed"] = instruction.stepUpConfirmed
        }
        return send(tenantId, "instruct", instruction.paymentId, idempotencyKey, claims)
    }

    override fun inquire(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        send(tenantId, "inquire", paymentId, idempotencyKey, emptyMap())

    override fun cancel(tenantId: String, paymentId: String, idempotencyKey: String): BankAnswer =
        send(tenantId, "cancel", paymentId, idempotencyKey, emptyMap())

    /** A recall (ADR-0047) names only the original transfer and the camt.056 reason. */
    override fun recall(tenantId: String, paymentId: String, originalEndToEndId: String, reasonCode: String, idempotencyKey: String) = send(
        tenantId,
        "recall",
        paymentId,
        idempotencyKey,
        linkedMapOf("original_end_to_end_id" to originalEndToEndId, "reason_code" to reasonCode),
    )

    override fun messages(tenantId: String, paymentId: String): List<BankMessage>? =
        ask(tenantId, "messages", paymentId, "msg-" + jti(), emptyMap(), "/v1/messages") { code, response ->
            when (code) {
                200 -> response.bodyTo(BankMessages::class.java)?.messages ?: throw BankUnavailable("empty answer")
                404 -> null
                501 -> throw MessagesNotOffered()
                else -> throw BankUnavailable("connector answered $code")
            }
        }

    private fun send(tenantId: String, act: String, paymentId: String, key: String, extra: Map<String, Any>): BankAnswer =
        ask(tenantId, act, paymentId, key, extra) { code, response ->
            when (code) {
                in 200..299 -> response.bodyTo(BankAnswer::class.java) ?: throw BankUnavailable("empty answer")
                404 -> BankAnswer("UNKNOWN_INSTRUCTION")
                else -> throw BankUnavailable("connector answered $code")
            }
        }!!

    private fun <T : Any> ask(
        tenantId: String,
        act: String,
        paymentId: String,
        key: String,
        extra: Map<String, Any>,
        path: String = "/v1/instructions",
        read: (Int, ConvertibleClientHttpResponse) -> T?,
    ): T? {
        val url = connectors.url(tenantId).resolve(path)
        val now = clock.instant().epochSecond
        val claims =
            linkedMapOf<String, Any>(
                "iss" to "facepal",
                "aud" to tenantId,
                "iat" to now,
                "exp" to now + lifetime.seconds,
                "jti" to jti(),
                "act" to act,
                "idempotency_key" to key,
                "payment_id" to paymentId,
            ) + extra
        val token =
            try {
                signer().sign(TYPE, mapper.writeValueAsString(claims))
            } catch (e: Exception) {
                throw BankUnavailable("instruction key unavailable: ${e.javaClass.simpleName}")
            }
        return try {
            client
                .post()
                .uri(url)
                .header("Idempotency-Key", key)
                .contentType(JWT)
                .body(token)
                .exchange { _, response -> read(response.statusCode.value(), response) }
        } catch (e: BankUnavailable) {
            throw e
        } catch (e: MessagesNotOffered) {
            throw e
        } catch (e: Exception) {
            throw BankUnavailable("connector call failed: ${e.javaClass.simpleName}")
        }
    }

    private fun jti(): String = ByteArray(24).also {
        random.nextBytes(it)
    }.let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    companion object {
        const val TYPE = "facepal-instruction+jwt"
        val JWT: MediaType = MediaType.parseMediaType("application/jwt")
    }
}
