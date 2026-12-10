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
 * The live service may route a share of calls to a canary; `model_version` in the answer says
 * which version scored. Before the first call it checks that the model was trained on the
 * engine's feature set, and refuses to use it otherwise.
 */
class V2RiskModel(
    private val baseUrl: String,
    private val featureSet: String,
    private val featureCount: Int,
    private val mapper: ObjectMapper,
    private val timeout: Duration,
    private val name: String = "facepal-risk",
    private val http: HttpClient = HttpClient.newBuilder().version(
        HttpClient.Version.HTTP_1_1,
    ).connectTimeout(Duration.ofMillis(200)).build(),
) : RiskModel {
    private val checked = AtomicReference<Pair<Long, Boolean>?>(null)

    override fun score(features: DoubleArray, requestId: String): ModelOutcome {
        require(features.size == featureCount)
        val started = System.nanoTime()
        fun ms() = (System.nanoTime() - started) / 1_000_000
        return try {
            if (!compatible()) return ModelOutcome.Unavailable("feature_set", ms())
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
            val res = http.send(post("$baseUrl/v2/models/$name/infer", body), HttpResponse.BodyHandlers.ofString())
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

    /** The metadata check, repeated every five minutes so a new version is checked too. */
    private fun compatible(): Boolean {
        val now = System.nanoTime()
        checked.get()?.let { (at, ok) -> if (now - at < FIVE_MINUTES) return ok }
        val res = http.send(
            HttpRequest.newBuilder(URI.create("$baseUrl/v2/models/$name")).timeout(Duration.ofSeconds(1)).GET().build(),
            HttpResponse.BodyHandlers.ofString(),
        )
        val ok = res.statusCode() == 200 && mapper.readTree(res.body())["parameters"]?.get("feature_set")?.asText() == featureSet
        checked.set(now to ok)
        return ok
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
        private const val FIVE_MINUTES = 300_000_000_000L
    }
}
