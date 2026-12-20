package example.facepal.riskengine.model

import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/** What the model said about one payment: probability, SHAP contributions (log-odds; last is the bias). */
data class ModelAnswer(val version: String, val probability: Double, val contributions: DoubleArray, val latencyMs: Long)

sealed interface ModelOutcome {
    data class Scored(val answer: ModelAnswer) : ModelOutcome

    /** `timeout`, `http_<status>`, `bad_answer`, `feature_set` or `unreachable`. */
    data class Unavailable(val reason: String, val latencyMs: Long) : ModelOutcome
}

fun interface RiskModel {
    fun score(features: DoubleArray, requestId: String): ModelOutcome
}

/**
 * A KServe InferenceService speaking the Open Inference Protocol (V2): ml/risk/facepal_risk/server.py.
 * `model_version` in the answer says which version scored. Before the first call, and once a
 * minute after, it reads the model's metadata: it refuses a model trained on another feature set,
 * and keeps a canary's share for [CanarySplit]. With workload TLS [http] presents the engine's SVID
 * and accepts only the model's (ADR-0054).
 */
class V2RiskModel(
    private val baseUrl: String,
    private val featureSet: String,
    private val featureCount: Int,
    private val mapper: ObjectMapper,
    private val timeout: Duration,
    private val name: String = "facepal-risk",
    private val http: () -> HttpClient = plainClient(),
) : RiskModel {
    private class Metadata(val at: Long, val ttl: Long, val reachable: Boolean, val compatible: Boolean, val trafficPercent: Int?)

    private val checked = AtomicReference<Metadata?>(null)

    override fun score(features: DoubleArray, requestId: String): ModelOutcome {
        require(features.size == featureCount)
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        return try {
            val meta = metadata()
            if (!meta.reachable) return ModelOutcome.Unavailable("unreachable", ms())
            if (!meta.compatible) return ModelOutcome.Unavailable("feature_set", ms())
            val body = mapper.writeValueAsString(
                mapOf(
                    "id" to requestId,
                    "inputs" to
                        listOf(
                            mapOf(
                                "name" to "features",
                                "datatype" to "FP64",
                                "shape" to listOf(1, featureCount),
                                "data" to features.toList(),
                            ),
                        ),
                ),
            )
            val res = http().send(post("$baseUrl/v2/models/$name/infer", body), HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) return ModelOutcome.Unavailable("http_${res.statusCode()}", ms())
            parse(res.body(), ms())?.let { ModelOutcome.Scored(it) } ?: ModelOutcome.Unavailable("bad_answer", ms())
        } catch (e: java.net.http.HttpTimeoutException) {
            ModelOutcome.Unavailable("timeout", ms())
        } catch (e: java.io.IOException) {
            ModelOutcome.Unavailable("unreachable", ms())
        }
    }

    private fun post(url: String, body: String) = HttpRequest.newBuilder(URI.create(url)).timeout(timeout)
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()

    /** The share of payments this model takes as a canary; null when it is not one or cannot say. */
    fun trafficPercent(): Int? = metadata().takeIf { it.compatible }?.trafficPercent

    /**
     * The metadata, read again every minute so a new version, or a new share, is seen. A model it
     * cannot reach is asked again after five seconds, not on every payment: a canary that is not
     * deployed costs the payments nothing.
     */
    private fun metadata(): Metadata {
        val now = System.nanoTime()
        checked.get()?.let { if (now - it.at < it.ttl) return it }
        val meta = try {
            val res = http().send(
                HttpRequest.newBuilder(URI.create("$baseUrl/v2/models/$name")).timeout(Duration.ofSeconds(1)).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            val params = if (res.statusCode() == 200) mapper.readTree(res.body())["parameters"] else null
            val share = params?.get("traffic_percent")?.takeIf { it.isInt }?.asInt()
            Metadata(now, ONE_MINUTE, true, params?.get("feature_set")?.asText() == featureSet, share)
        } catch (e: java.io.IOException) {
            Metadata(now, FIVE_SECONDS, false, false, null)
        }
        checked.set(meta)
        return meta
    }

    internal fun parse(json: String, latencyMs: Long): ModelAnswer? {
        val doc = mapper.readTree(json)
        val outputs = doc["outputs"]?.associateBy { it["name"].asText() } ?: return null
        val p = outputs["probability"]?.get("data")?.get(0)?.asDouble() ?: return null
        val c = outputs["contributions"]?.get("data")?.map { it.asDouble() } ?: return null
        if (c.size != featureCount + 1 || p.isNaN() || p !in 0.0..1.0) return null
        return ModelAnswer(doc["model_version"]?.asText() ?: "unknown", p, c.toDoubleArray(), latencyMs)
    }

    companion object {
        private const val ONE_MINUTE = 60_000_000_000L
        private const val FIVE_SECONDS = 5_000_000_000L

        fun plainClient(): () -> HttpClient {
            val c = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(200)).build()
            return { c }
        }
    }
}
