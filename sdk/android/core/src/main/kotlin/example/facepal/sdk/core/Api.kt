package example.facepal.sdk.core

import kotlinx.serialization.json.jsonObject
import okhttp3.CertificatePinner
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit

/** A problem answer from FacePal (RFC 9457 with a FacePal `code`). */
class FacePalProblem(val status: Int, val code: String) : RuntimeException("$status $code")

/** The answer to an approval: 202 with the payment. */
data class ApprovalAccepted(val paymentId: String, val status: String)

/**
 * The phone's calls to FacePal over HTTPS with certificate pinning. Every call that needs the
 * device carries a fresh device proof; writes carry an Idempotency-Key the caller keeps across
 * retries so a repeat cannot approve twice.
 */
class FacePalApi(private val env: FacePalEnvironment, base: OkHttpClient = OkHttpClient()) {
    private val http: OkHttpClient = base.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .followRedirects(false)
        .apply {
            if (env.pins.isNotEmpty()) {
                certificatePinner(CertificatePinner.Builder().apply { env.pins.forEach { add(env.apiBase.host, it) } }.build())
            }
        }
        .build()

    fun jwks(): Jwks = Jwks.parse(get("/.well-known/jwks.json", null))

    fun sdkSettings(tenantId: String): String {
        require(Regex("^[a-z][a-z0-9]{1,39}$").matches(tenantId)) { "bad bank ID" }
        val body = JSON.parseToJsonElement(get("/v1/sdk-settings/$tenantId", null)).jsonObject
        return body.str("settings_jws") ?: throw IOException("settings answer without settings_jws")
    }

    fun paymentRequest(requestId: String, proofs: DeviceProofs): PayerRequest {
        require(LinkVerifier.REQUEST_ID.matches(requestId)) { "bad request ID" }
        val path = "/v1/payment-requests/$requestId"
        return PayerRequest.parse(get(path, proofs.forRequest("GET", path)))
    }

    fun submitApproval(
        requestId: String,
        approvalJws: String,
        evidence: EvidenceRecord,
        idempotencyKey: String,
        proofs: DeviceProofs,
    ): ApprovalAccepted {
        require(LinkVerifier.REQUEST_ID.matches(requestId)) { "bad request ID" }
        val path = "/v1/payment-requests/$requestId/approval"
        val body = "{\"approval_jws\":${quote(approvalJws)},\"liveness_evidence\":${quote(evidence.base64url)}}"
        val req = Request.Builder()
            .url(env.apiBase.newBuilder().encodedPath(path).build())
            .header("Idempotency-Key", idempotencyKey)
            .header("X-FacePal-App-Attestation", proofs.forRequest("POST", path))
            .post(body.toRequestBody(JSON_TYPE))
            .build()
        http.newCall(req).execute().use { res ->
            val text = read(res)
            if (res.code != 202) throw problem(res, text)
            val o = JSON.parseToJsonElement(text).jsonObject
            return ApprovalAccepted(o.str("id") ?: throw IOException("no payment id"), o.str("status") ?: "AUTHORISED")
        }
    }

    private fun get(path: String, proof: String?): String {
        val req = Request.Builder().url(env.apiBase.newBuilder().encodedPath(path).build()).get()
            .apply { proof?.let { header("X-FacePal-App-Attestation", it) } }
            .build()
        http.newCall(req).execute().use { res ->
            val text = read(res)
            if (res.code != 200) throw problem(res, text)
            return text
        }
    }

    private fun read(res: Response): String {
        val src = res.body?.source() ?: return ""
        if (src.request(MAX + 1)) throw IOException("answer too large")
        return src.buffer.readUtf8()
    }

    private fun problem(res: Response, text: String): FacePalProblem {
        val code = runCatching { JSON.parseToJsonElement(text).jsonObject.str("code") }.getOrNull() ?: "HTTP_${res.code}"
        return FacePalProblem(res.code, code)
    }

    companion object {
        private val JSON_TYPE = "application/json".toMediaType()
        private const val MAX = 64L * 1024
    }
}
