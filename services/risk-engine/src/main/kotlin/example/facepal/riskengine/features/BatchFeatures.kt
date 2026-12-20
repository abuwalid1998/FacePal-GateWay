package example.facepal.riskengine.features

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/** The daily merchant features. Never fails: anything it cannot read is unknown (-1). */
fun interface BatchFeatures {
    fun forMerchant(merchantId: String): BatchValues
}

/**
 * The Feast feature server (`/get-online-features`, feature service `risk_model_v1`), which
 * reads the Redis online store. Its answer is column-wise: one result per feature, each with
 * a value and a status per entity. A slow or failed answer costs two features, never a payment
 * (ADR-0023). With workload TLS [http] presents the engine's SVID (ADR-0054).
 */
class FeastBatchFeatures(
    private val baseUrl: String,
    private val mapper: ObjectMapper,
    private val timeout: Duration = Duration.ofMillis(15),
    private val http: () -> HttpClient = plain,
) : BatchFeatures {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun forMerchant(merchantId: String): BatchValues {
        val body = mapper.writeValueAsString(
            mapOf(
                "feature_service" to "risk_model_v1",
                "entities" to mapOf("merchant_id" to listOf(merchantId)),
            ),
        )
        return try {
            val req = HttpRequest.newBuilder(URI.create("$baseUrl/get-online-features"))
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val res = http().send(req, HttpResponse.BodyHandlers.ofString())
            if (res.statusCode() != 200) {
                log.warn("feast answered {}", res.statusCode())
                return BatchValues()
            }
            parse(res.body())
        } catch (e: Exception) {
            log.warn("feast unavailable: {}", e.javaClass.simpleName)
            BatchValues()
        }
    }

    internal fun parse(json: String): BatchValues {
        val doc = mapper.readTree(json)
        val names = doc["metadata"]["feature_names"].map { it.asText() }
        fun value(name: String): Double {
            val i = names.indexOf(name)
            if (i < 0) return BatchValues.UNKNOWN
            val r = doc["results"][i]
            val v = r["values"][0]
            return if (r["statuses"][0].asText() == "PRESENT" && v != null && v.isNumber) v.asDouble() else BatchValues.UNKNOWN
        }
        return BatchValues(value("merchant_fraud_rate_30d"), value("merchant_age_days"))
    }
}

private val plainFeast = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofMillis(200)).build()
private val plain: () -> HttpClient = { plainFeast }
