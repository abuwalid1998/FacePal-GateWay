package example.facepal.merchantapi.downstream

import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient

/** An answer from another FacePal service: its status and body, problems included. */
data class Answer(val status: Int, val body: String)

/** payment-v1 on the payment request service, called with the merchant's bank as tenant. */
interface PaymentRequestService {
    fun create(tenantId: String, idempotencyKey: String, body: Map<String, Any?>): Answer

    /** The request as the phone sees it; 410 once it has expired. */
    fun get(requestId: String): Answer

    fun cancel(tenantId: String, requestId: String, idempotencyKey: String): Answer
}

/** The transaction engine's in-cell refund endpoint (ADR-0017). */
fun interface EngineService {
    fun refund(idempotencyKey: String, body: Map<String, Any?>): Answer
}

/** 2xx and 4xx come back as they are; anything else is "try again" for the merchant. */
private fun call(spec: RestClient.RequestHeadersSpec<*>, service: String): Answer = try {
    spec.exchange { _, response ->
        val code = response.statusCode.value()
        if (code >= 500) throw unavailable(service)
        Answer(code, response.body.readAllBytes().toString(Charsets.UTF_8))
    }!!
} catch (e: ApiProblem) {
    throw e
} catch (e: Exception) {
    throw unavailable(service)
}

private fun unavailable(service: String) =
    ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "${service}_UNAVAILABLE", "try again with the same Idempotency-Key")

class HttpPaymentRequestService(private val client: RestClient) : PaymentRequestService {
    override fun create(tenantId: String, idempotencyKey: String, body: Map<String, Any?>) = call(
        client
            .post()
            .uri("/v1/payment-requests")
            .header(TENANT, tenantId)
            .header("Idempotency-Key", idempotencyKey)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body),
        "PAYMENT_REQUESTS",
    )

    override fun get(requestId: String) = call(client.get().uri("/v1/payment-requests/{id}", requestId), "PAYMENT_REQUESTS")

    override fun cancel(tenantId: String, requestId: String, idempotencyKey: String) = call(
        client
            .post()
            .uri("/v1/payment-requests/{id}/cancellations", requestId)
            .header(TENANT, tenantId)
            .header("Idempotency-Key", idempotencyKey),
        "PAYMENT_REQUESTS",
    )

    companion object {
        const val TENANT = "X-FacePal-Tenant"
    }
}

class HttpEngineService(private val client: RestClient) : EngineService {
    override fun refund(idempotencyKey: String, body: Map<String, Any?>) = call(
        client
            .post()
            .uri("/internal/v1/refunds")
            .header("Idempotency-Key", idempotencyKey)
            .contentType(MediaType.APPLICATION_JSON)
            .body(body),
        "ENGINE",
    )
}
