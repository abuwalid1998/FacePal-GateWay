package example.facepal.samplebank

import example.facepal.sdk.core.EnrolmentForwarder
import example.facepal.sdk.core.EnrolmentReceipt
import example.facepal.sdk.core.FacePalProblem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.IOException

/**
 * The sample bank's back end. A real bank's app sends the enrolment to its own server, which
 * checks the customer's session and passes it to its FacePal connector (`POST /local/v1/enrolments`,
 * stage O). In sandbox the sample posts to that path directly on a test back end.
 */
class BankBackend(private val base: String, private val http: OkHttpClient = OkHttpClient()) : EnrolmentForwarder {
    override fun forward(body: String, idempotencyKey: String): EnrolmentReceipt {
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/local/v1/enrolments")
            .header("Idempotency-Key", idempotencyKey)
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        try {
            http.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (res.code != 201 && res.code != 200) {
                    val code =
                        runCatching { JSONObject(text).optString("code") }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "HTTP_${res.code}"
                    throw FacePalProblem(res.code, code)
                }
                return EnrolmentReceipt.parse(text)
            }
        } catch (e: IOException) {
            throw FacePalProblem(503, "BANK_UNAVAILABLE")
        }
    }
}
