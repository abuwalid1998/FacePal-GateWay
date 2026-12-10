package example.facepal.merchantapi.api

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.registry.Registry
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

/**
 * Sandbox keys for merchants of sandbox banks (M.4). In-cell only: the developer portal and
 * operators call it; the cell router routes no public path here. The secret is in the answer
 * once and is never stored in plaintext or logged.
 */
@RestController
class SandboxController(private val registry: Registry, private val mapper: ObjectMapper) {
    @PostMapping("/internal/v1/sandbox/merchants/{merchantId}/keys")
    fun issue(
        @PathVariable merchantId: String,
        @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<Map<String, String>> {
        val body =
            runCatching { mapper.readTree(raw) }.getOrNull()
                ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "a JSON body with webhook_url")
        val url = body.path("webhook_url").asText("")
        if (url.isBlank() || body.size() != 1) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "only webhook_url")
        val keys = registry.issueSandboxKeys(merchantId, url, key)
        return ResponseEntity.status(HttpStatus.CREATED).header("Cache-Control", "no-store").body(
            linkedMapOf(
                "merchant_id" to keys.merchantId,
                "client_id" to keys.clientId,
                "webhook_secret" to keys.webhookSecret,
                "webhook_url" to keys.webhookUrl,
            ),
        )
    }

    /**
     * A test terminal's client certificate subject (Q.4). The subject is not a secret; the key
     * behind the certificate never leaves the terminal. Sandbox banks only. Registering the same
     * subject again changes nothing, so the Idempotency-Key needs no record of its own.
     */
    @PostMapping("/internal/v1/sandbox/terminals/{terminalId}/certificates")
    fun terminalCertificate(
        @PathVariable terminalId: String,
        @Suppress("UNUSED_PARAMETER") @RequestHeader("Idempotency-Key") key: String,
        @RequestBody raw: String,
    ): ResponseEntity<Map<String, String>> {
        val body = runCatching { mapper.readTree(raw) }.getOrNull()
        val subject = body?.path("subject")?.asText("").orEmpty()
        if (body == null || body.size() != 1 || subject.isBlank() || subject.length > 255) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "only subject, 1 to 255 characters")
        }
        val merchant = registry.registerSandboxTerminalCertificate(terminalId, subject)
        return ResponseEntity.status(HttpStatus.CREATED).body(
            linkedMapOf("terminal_id" to terminalId, "merchant_id" to merchant, "subject" to subject),
        )
    }
}
