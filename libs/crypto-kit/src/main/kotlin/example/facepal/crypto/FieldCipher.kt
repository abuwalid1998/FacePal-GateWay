package example.facepal.crypto

import com.nimbusds.jose.util.JSONObjectUtils
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64

/**
 * Field encryption for references (account tokens, customer references) that a service must
 * keep but never store readable (design 4.9, ADR-0015). Every ciphertext is bound to a context
 * (for example "<tenant>/<fpid>" or a payment ID), so a value copied into another row does not
 * decrypt. Services never hold the key: Vault Transit does, backed by the HSM in the sites.
 */
interface FieldCipher {
    fun encrypt(plaintext: String, context: String): String

    fun decrypt(ciphertext: String, context: String): String

    /** A keyed hash, stable over time, for lookups such as "this customer already has an FPID". */
    fun hmac(input: String): String
}

class VaultUnavailable(message: String) : RuntimeException(message)

/**
 * Vault Transit over HTTP with a derived key (`derived=true`, created by
 * platform/security/vault/configure.sh). The token is read from a file on each call, so the
 * Vault agent can renew it (`/vault/secrets/token` in the cluster). Transit ignores context for
 * HMAC, so callers put what must differ (the tenant) into the input; [hmacKeyVersion] pins the
 * HMAC to one key version so that rotating the key for new ciphertexts keeps lookups stable.
 * Vault's error text can echo input, so it is never passed on.
 */
class VaultTransit(
    address: String,
    private val tokenFile: String,
    private val key: String,
    private val mount: String = "transit",
    private val hmacKeyVersion: Int = 1,
    private val timeout: Duration = Duration.ofSeconds(2),
) : FieldCipher {
    private val base = address.trimEnd('/')
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()

    init {
        require(Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(key) && Regex("^[a-z0-9][a-z0-9_-]{0,63}$").matches(mount)) {
            "transit key and mount are plain names"
        }
    }

    override fun encrypt(plaintext: String, context: String): String =
        call("encrypt", mapOf("plaintext" to b64(plaintext), "context" to b64(context)))["ciphertext"] as String

    override fun decrypt(ciphertext: String, context: String): String {
        require(ciphertext.startsWith("vault:v")) { "not a Transit ciphertext" }
        val plain = call("decrypt", mapOf("ciphertext" to ciphertext, "context" to b64(context)))["plaintext"] as String
        return String(Base64.getDecoder().decode(plain), Charsets.UTF_8)
    }

    override fun hmac(input: String): String =
        call("hmac", mapOf("input" to b64(input), "key_version" to hmacKeyVersion, "algorithm" to "sha2-256"))["hmac"] as String

    private fun call(op: String, body: Map<String, Any>): Map<String, Any?> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$base/v1/$mount/$op/$key"))
                .timeout(timeout)
                .header("X-Vault-Token", File(tokenFile).readText().trim())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSONObjectUtils.toJSONString(body)))
                .build()
        val response =
            try {
                http.send(request, HttpResponse.BodyHandlers.ofString())
            } catch (e: java.io.IOException) {
                throw VaultUnavailable("Vault Transit $op: ${e.javaClass.simpleName}")
            }
        if (response.statusCode() !in 200..299) throw VaultUnavailable("Vault Transit $op answered ${response.statusCode()}")
        val data = JSONObjectUtils.parse(response.body())["data"]
        @Suppress("UNCHECKED_CAST")
        return data as? Map<String, Any?> ?: throw VaultUnavailable("Vault Transit $op returned no data")
    }

    private fun b64(s: String) = Base64.getEncoder().encodeToString(s.toByteArray(Charsets.UTF_8))
}
