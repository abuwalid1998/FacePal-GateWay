package example.facepal.pos

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** An RFC 9457 answer from the merchant API with FacePal's stable `code`. */
class MerchantProblem(val status: Int, val code: String, val retryAfterSeconds: Long? = null) : RuntimeException("$status $code") {
    /** Worth repeating with the same Idempotency-Key. */
    val transient: Boolean get() = status == 429 || status >= 500
}

/** A request the till may present: merchant-v1 `PaymentRequest`. */
data class PresentedRequest(
    val id: String,
    val paymentId: String,
    val status: String,
    val amount: Money,
    val linkUrl: String,
    val qrPayload: String,
    val ndefUri: String?,
    val expiresAt: Instant,
)

/** merchant-v1 `PaymentResult`. */
data class PaymentResult(
    val requestId: String,
    val paymentId: String,
    val status: String,
    val posResult: String,
    val endToEndId: String?,
    val amount: Money?,
    val orderReference: String?,
)

data class RefundAnswer(val id: String, val paymentId: String, val status: String, val amount: Money)

data class TerminalEntry(val id: String, val location: String?, val status: String)

/** What the till asks for. A [payerAlias] makes it a request to the customer's phone number. */
data class Order(val amount: Money, val orderReference: String? = null, val payerAlias: PayerAlias? = null) {
    init {
        require(orderReference == null || orderReference.length in 1..35) { "order reference is 1 to 35 characters" }
    }
}

/**
 * How the terminal proves who it is. In production the terminal's client certificate (mTLS, kept
 * in the terminal's key store) is configured on the OkHttpClient and nothing is added here; the
 * cell router then names the terminal, which may create requests only for itself.
 */
fun interface MerchantAuth {
    fun apply(builder: Request.Builder)

    companion object {
        /** Production and sandbox: the client certificate is on the HTTP client. */
        val CLIENT_CERTIFICATE = MerchantAuth { }

        /**
         * A local stack without the edge (make e2e): send the headers the cell router would add for
         * a terminal certificate with [subject]. Refused for anything but a loopback merchant API.
         */
        fun localCell(base: HttpUrl, tenant: String, subject: String): MerchantAuth {
            require(base.host == "127.0.0.1" || base.host == "localhost") { "router headers are for a local stack only" }
            return MerchantAuth {
                it.header("X-FacePal-Tenant", tenant)
                it.header("X-FacePal-Caller", "mtls")
                it.header("X-FacePal-Client", subject)
            }
        }
    }
}

/** merchant-v1 (contracts/openapi/merchant-v1.yaml) as a terminal uses it. Every POST carries the caller's Idempotency-Key. */
class MerchantApi(
    base: String,
    val terminalId: String,
    private val auth: MerchantAuth = MerchantAuth.CLIENT_CERTIFICATE,
    client: OkHttpClient = OkHttpClient(),
) {
    private val base: HttpUrl = base.toHttpUrl()
    private val http =
        client.newBuilder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).followRedirects(false).build()

    init {
        require(this.base.isHttps || this.base.host == "127.0.0.1" || this.base.host == "localhost") { "the merchant API is https" }
        require(terminalId.length in 1..40) { "terminal ID is 1 to 40 characters" }
    }

    fun create(order: Order, idempotencyKey: String): PresentedRequest {
        val body =
            buildJsonObject {
                put("terminal_id", terminalId)
                put("amount", order.amount.amount)
                put("currency", order.amount.currency)
                order.orderReference?.let { put("order_reference", it) }
                put("channel", if (order.payerAlias == null) "pos_nfc_qr" else "pos_push")
                order.payerAlias?.let { put("payer_alias", it.e164) }
            }
        val o = post("/v1/payment-requests", body.toString(), idempotencyKey)
        return PresentedRequest(
            id = o.req("id"),
            paymentId = o.req("payment_id"),
            status = o.req("status"),
            amount = Money(o.req("amount"), o.req("currency")),
            linkUrl = o.req("link_url"),
            qrPayload = o.req("qr_payload"),
            ndefUri = o.opt("ndef_uri"),
            expiresAt = Instant.parse(o.req("expires_at")),
        )
    }

    /** Long-poll: answers when the till has something to show, or after [waitSeconds]. */
    fun result(requestId: String, waitSeconds: Int): PaymentResult {
        require(REQUEST_ID.matches(requestId)) { "bad request ID" }
        require(waitSeconds in 0..30)
        val url = base.newBuilder().addPathSegments(
            "v1/payment-requests/$requestId/result",
        ).addQueryParameter("wait", "$waitSeconds").build()
        val call = http.newBuilder().readTimeout(waitSeconds + 10L, TimeUnit.SECONDS).build()
        return paymentResult(send(call, Request.Builder().url(url).get()))
    }

    fun cancel(requestId: String, idempotencyKey: String): PaymentResult {
        require(REQUEST_ID.matches(requestId)) { "bad request ID" }
        return paymentResult(post("/v1/payment-requests/$requestId/cancellations", "", idempotencyKey))
    }

    fun refund(paymentId: String, amount: Money, reason: String?, idempotencyKey: String): RefundAnswer {
        require(PAYMENT_ID.matches(paymentId)) { "bad payment ID" }
        val body =
            buildJsonObject {
                put("payment_id", paymentId)
                put("amount", amount.amount)
                put("currency", amount.currency)
                reason?.let { put("reason", it.take(140)) }
            }
        val o = post("/v1/refunds", body.toString(), idempotencyKey)
        return RefundAnswer(o.req("id"), o.req("payment_id"), o.req("status"), Money(o.req("amount"), o.req("currency")))
    }

    fun terminals(): List<TerminalEntry> {
        val o = send(http, Request.Builder().url(base.resolve("/v1/terminals")!!).get())
        return (o["items"] as? kotlinx.serialization.json.JsonArray ?: throw IOException("terminals answer without items")).map {
            val t = it.jsonObject
            TerminalEntry(t.req("id"), t.opt("location"), t.req("status"))
        }
    }

    private fun post(path: String, json: String, idempotencyKey: String): JsonObject {
        require(idempotencyKey.length in 1..255) { "Idempotency-Key is 1 to 255 characters" }
        val req =
            Request.Builder()
                .url(base.resolve(path)!!)
                .header("Idempotency-Key", idempotencyKey)
                .post(json.toRequestBody(JSON_TYPE))
        return send(http, req)
    }

    private fun send(client: OkHttpClient, builder: Request.Builder): JsonObject {
        auth.apply(builder)
        builder.header("Accept", "application/json")
        client.newCall(builder.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            val json = runCatching { JSON.parseToJsonElement(text).jsonObject }.getOrNull()
            if (!resp.isSuccessful) {
                val code = json?.opt("code") ?: "HTTP_${resp.code}"
                throw MerchantProblem(resp.code, code, resp.header("Retry-After")?.toLongOrNull())
            }
            return json ?: throw IOException("the merchant API answered without JSON")
        }
    }

    private fun paymentResult(o: JsonObject) = PaymentResult(
        requestId = o.req("request_id"),
        paymentId = o.req("payment_id"),
        status = o.req("status"),
        posResult = o.req("pos_result"),
        endToEndId = o.opt("end_to_end_id"),
        amount = o.opt("amount")?.let { a -> o.opt("currency")?.let { Money(a, it) } },
        orderReference = o.opt("order_reference"),
    )

    companion object {
        val REQUEST_ID = Regex("^rq_[0-9A-HJKMNP-TV-Z]{26}$")
        val PAYMENT_ID = Regex("^pay_[0-9A-HJKMNP-TV-Z]{26}$")
        private val JSON = Json { ignoreUnknownKeys = true }
        private val JSON_TYPE = "application/json".toMediaType()
    }
}

private fun JsonObject.opt(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

private fun JsonObject.req(name: String): String = opt(name) ?: throw IOException("merchant API answer without $name")
