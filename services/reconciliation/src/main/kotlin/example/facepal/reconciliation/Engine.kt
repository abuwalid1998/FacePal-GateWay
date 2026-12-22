package example.facepal.reconciliation

import com.fasterxml.jackson.annotation.JsonProperty
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient
import java.io.InputStream
import java.time.Instant

data class BreakOutcome(@JsonProperty("payment_id") val paymentId: String, val kind: String)

data class Outcomes(@JsonProperty("run_id") val runId: String, val final: List<String>, val breaks: List<BreakOutcome>)

data class Applied(
    val finalised: List<String> = emptyList(),
    val unchanged: List<String> = emptyList(),
    val refused: List<String> = emptyList(),
    val exceptions: Map<String, String> = emptyMap(),
)

/** The engine in this cell (ADR-0034): FacePal's records and the run's outcomes. */
interface Engine {
    /** Streams the bank's records for [from, to) to [read], as the engine's CSV; [rail] is bank or card (ADR-0078). */
    fun records(tenant: String, from: Instant, to: Instant, rail: String, read: (InputStream) -> Unit)

    fun apply(tenant: String, outcomes: Outcomes, idempotencyKey: String): Applied
}

class HttpEngine(private val client: RestClient) : Engine {
    override fun records(tenant: String, from: Instant, to: Instant, rail: String, read: (InputStream) -> Unit) {
        client
            .get()
            .uri {
                it.path("/internal/v1/reconciliation/records").queryParam("from", from.toString()).queryParam("to", to.toString())
                    .queryParam("rail", rail).build()
            }
            .header(TENANT, tenant)
            .accept(MediaType("text", "csv"))
            .exchange { _, res ->
                if (!res.statusCode.is2xxSuccessful) throw EngineUnavailable("records: ${res.statusCode.value()}")
                res.body.use(read)
            }
    }

    override fun apply(tenant: String, outcomes: Outcomes, idempotencyKey: String): Applied = client
        .post()
        .uri("/internal/v1/reconciliation/outcomes")
        .header(TENANT, tenant)
        .header("Idempotency-Key", idempotencyKey)
        .contentType(MediaType.APPLICATION_JSON)
        .body(outcomes)
        .exchange { _, res ->
            if (!res.statusCode.is2xxSuccessful) throw EngineUnavailable("outcomes: ${res.statusCode.value()}")
            res.bodyTo(object : ParameterizedTypeReference<Applied>() {}) ?: Applied()
        } ?: Applied()

    companion object {
        const val TENANT = "X-FacePal-Tenant"
    }
}

class EngineUnavailable(detail: String) : RuntimeException(detail)
