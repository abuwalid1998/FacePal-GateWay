package example.facepal.dashboardbff.actions

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.reads.GatewayHealth
import example.facepal.kit.TraceHolder
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Instant

/** The gateway's answer: its status and, for a refusal, its problem code. Null status: no answer. */
data class GatewayResult(val status: Int?, val code: String?) {
    val succeeded get() = status != null && status in 200..299

    /**
     * Worth sending again with the same Idempotency-Key: no answer, a 5xx or 429. Not 501: the
     * cell does not serve the operation yet (OPERATION_NOT_AVAILABLE), and asking again will not change that.
     */
    val retryable get() = status == null || (status >= 500 && status != 501) || status == 429
}

/** A read's answer: the status (null: no answer), the problem code, and the JSON object. */
data class GatewayRead(val status: Int?, val code: String?, val body: Map<String, Any?>?)

/** An open event stream (gateway-v1 streamEvents), or why there is none. */
data class GatewayStream(val status: Int?, val code: String?, val body: java.io.InputStream?)

interface GatewayClient {
    fun send(call: GatewayCall, idempotencyKey: String, actor: String, checker: String?): GatewayResult

    /** A gateway-v1 read: [path] under /v1 and an already allow-listed query. No acting user. */
    fun read(path: String, query: List<Pair<String, String>>): GatewayRead

    /** Opens gateway-v1 `streamEvents`, resuming after [lastEventId] when given. */
    fun stream(lastEventId: String?): GatewayStream
}

/**
 * gateway-v1 over the edge with OAuth 2.0 client credentials (ADR-0012); mutual TLS is the
 * proxy's job in the cluster. The token is kept until 30 seconds before it expires.
 */
class HttpGatewayClient(private val p: DashboardProperties.Gateway, private val clock: Clock, private val health: GatewayHealth? = null) :
    GatewayClient {
    private val http = HttpClient.newBuilder().connectTimeout(p.timeout).build()

    @Volatile private var token: Pair<String, Instant>? = null

    override fun send(call: GatewayCall, idempotencyKey: String, actor: String, checker: String?): GatewayResult {
        val bearer = runCatching { bearer() }.getOrElse { return GatewayResult(null, "GATEWAY_TOKEN_UNAVAILABLE") }
        val body = call.body?.let { HttpRequest.BodyPublishers.ofByteArray(it) } ?: HttpRequest.BodyPublishers.noBody()
        val builder =
            HttpRequest
                .newBuilder(URI.create(p.url.trimEnd('/') + call.path))
                .timeout(p.timeout)
                .header("Authorization", "Bearer $bearer")
                .header("Idempotency-Key", idempotencyKey)
                .header("X-FacePal-Actor", actor)
                .method(call.method, body)
        if (call.body != null) builder.header("Content-Type", "application/json")
        checker?.let { builder.header("X-FacePal-Checker", it) }
        TraceHolder.get()?.let { builder.header("traceparent", it) }
        val response =
            measured {
                try {
                    http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
                } catch (e: java.io.IOException) {
                    null
                }
            } ?: return GatewayResult(null, "GATEWAY_UNAVAILABLE")
        if (response.statusCode() == 401) token = null
        val code =
            if (response.statusCode() in 200..299) {
                null
            } else {
                runCatching { JSONObjectUtils.parse(response.body())["code"] as? String }.getOrNull()
                    ?.takeIf { CODE.matches(it) } ?: "HTTP_${response.statusCode()}"
            }
        return GatewayResult(response.statusCode(), code)
    }

    override fun read(path: String, query: List<Pair<String, String>>): GatewayRead {
        val bearer = runCatching { bearer() }.getOrElse { return GatewayRead(null, "GATEWAY_TOKEN_UNAVAILABLE", null) }
        val qs = query.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
        val request =
            HttpRequest
                .newBuilder(URI.create(p.url.trimEnd('/') + path + if (qs.isEmpty()) "" else "?$qs"))
                .timeout(p.timeout)
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "application/json")
                .GET()
                .build()
        val response =
            measured {
                try {
                    http.send(request, HttpResponse.BodyHandlers.ofString())
                } catch (e: java.io.IOException) {
                    null
                }
            } ?: return GatewayRead(null, "GATEWAY_UNAVAILABLE", null)
        if (response.statusCode() == 401) token = null
        val json = runCatching { JSONObjectUtils.parse(response.body()) }.getOrNull()
        if (response.statusCode() in 200..299) return GatewayRead(response.statusCode(), null, json ?: emptyMap())
        val code = (json?.get("code") as? String)?.takeIf { CODE.matches(it) } ?: "HTTP_${response.statusCode()}"
        return GatewayRead(response.statusCode(), code, null)
    }

    override fun stream(lastEventId: String?): GatewayStream {
        val bearer = runCatching { bearer() }.getOrElse { return GatewayStream(null, "GATEWAY_TOKEN_UNAVAILABLE", null) }
        val builder =
            HttpRequest
                .newBuilder(URI.create(p.url.trimEnd('/') + "/events/stream"))
                .timeout(p.timeout) // until the response starts; the stream itself runs as long as the gateway keeps it
                .header("Authorization", "Bearer $bearer")
                .header("Accept", "text/event-stream")
                .GET()
        lastEventId?.let { builder.header("Last-Event-ID", it) }
        val response =
            measured {
                try {
                    http.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
                } catch (e: java.io.IOException) {
                    null
                }
            } ?: return GatewayStream(null, "GATEWAY_UNAVAILABLE", null)
        if (response.statusCode() == 200) return GatewayStream(200, null, response.body())
        response.body().close()
        if (response.statusCode() == 401) token = null
        return GatewayStream(response.statusCode(), "HTTP_${response.statusCode()}", null)
    }

    /** Times one call to gateway-v1 and tells [health] whether it was answered (ADR-0029). */
    private fun <T> measured(call: () -> HttpResponse<T>?): HttpResponse<T>? {
        val start = System.nanoTime()
        val response = call()
        health?.record(response?.statusCode(), (System.nanoTime() - start) / 1_000_000)
        return response
    }

    private fun bearer(): String {
        val now = clock.instant()
        token?.let { (t, until) -> if (now.isBefore(until)) return t }
        val form =
            mapOf(
                "grant_type" to "client_credentials",
                "client_id" to p.clientId,
                "client_secret" to File(p.clientSecretFile).readText().trim(),
            ).entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, Charsets.UTF_8)}" }
        val response =
            http.send(
                HttpRequest.newBuilder(URI.create(p.tokenUrl)).timeout(p.timeout)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        check(response.statusCode() == 200) { "token endpoint answered ${response.statusCode()}" }
        val json = JSONObjectUtils.parse(response.body())
        val t = json["access_token"] as String
        val lifetime = (json["expires_in"] as? Number)?.toLong() ?: 60L
        token = t to now.plusSeconds((lifetime - 30).coerceAtLeast(1))
        return t
    }

    companion object {
        private val CODE = Regex("^[A-Z0-9_:.]{1,80}$")
    }
}
