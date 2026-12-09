package example.facepal.fpidvault.vault

import com.fasterxml.jackson.databind.JsonNode
import org.springframework.web.client.RestClient
import java.io.File
import java.util.Base64

/**
 * Field encryption for reference fields (design 4.9, ADR-0015). Every ciphertext is bound to a
 * context, "<tenant>/<fpid>", so a value copied into another customer's row does not decrypt.
 * The service never holds the key: in the sites Vault Transit is backed by the HSM.
 */
interface FieldCipher {
    fun encrypt(plaintext: String, context: String): String

    fun decrypt(ciphertext: String, context: String): String

    /** A keyed hash, stable over time, for lookups such as "this customer already has an FPID". */
    fun hmac(input: String): String
}

class VaultUnavailable(message: String) : RuntimeException(message)

/**
 * Vault Transit over HTTP. The token is read from a file on each call, so the Vault agent can
 * renew it (`/vault/secrets/token` in the cluster). A derived key ignores context for HMAC, so
 * callers put the tenant into the input; [hmacKeyVersion] pins the HMAC to one key version so
 * that rotating the key for new ciphertexts does not change lookup hashes.
 */
class VaultTransit(
    private val client: RestClient,
    private val tokenFile: String,
    private val key: String = "fpid-vault",
    private val mount: String = "transit",
    private val hmacKeyVersion: Int = 1,
) : FieldCipher {
    override fun encrypt(plaintext: String, context: String): String =
        call("encrypt", mapOf("plaintext" to b64(plaintext), "context" to b64(context)))["ciphertext"].asText()

    override fun decrypt(ciphertext: String, context: String): String {
        require(ciphertext.startsWith("vault:v")) { "not a Transit ciphertext" }
        val plain = call("decrypt", mapOf("ciphertext" to ciphertext, "context" to b64(context)))["plaintext"].asText()
        return String(Base64.getDecoder().decode(plain), Charsets.UTF_8)
    }

    override fun hmac(input: String): String =
        call("hmac", mapOf("input" to b64(input), "key_version" to hmacKeyVersion, "algorithm" to "sha2-256"))["hmac"].asText()

    private fun call(op: String, body: Map<String, Any>): JsonNode {
        val token = File(tokenFile).readText().trim()
        val answer =
            client
                .post()
                .uri("/v1/{mount}/{op}/{key}", mount, op, key)
                .header("X-Vault-Token", token)
                .body(body)
                .exchange { _, response ->
                    // Vault's error text can echo input; never pass it on.
                    if (!response.statusCode.is2xxSuccessful) {
                        throw VaultUnavailable(
                            "Vault Transit $op answered ${response.statusCode.value()}",
                        )
                    }
                    response.bodyTo(JsonNode::class.java)
                }
        return answer?.get("data") ?: throw VaultUnavailable("Vault Transit $op returned no data")
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
}
