package example.facepal.merchantapi.webhooks

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.registry.Merchant
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.web.client.RestClient

/** The notification service's in-cell API (services/notifications, ADR-0018). */
interface NotificationService {
    /** Registers or replaces the merchant's endpoint and secret. Throws 400 for a refused URL, 503 when unreachable. */
    fun putEndpoint(merchant: Merchant, url: String, secret: String, idempotencyKey: String)

    /** Hands one event over; returns the HTTP status, 0 when nothing answered. */
    fun webhook(id: String, merchant: Merchant, type: String, paymentId: String, body: String): Int
}

fun endpointId(m: Merchant) = "merchant:${m.id}"

class HttpNotificationService(private val client: RestClient, private val mapper: ObjectMapper) : NotificationService {
    override fun putEndpoint(merchant: Merchant, url: String, secret: String, idempotencyKey: String) {
        val status =
            try {
                client
                    .put()
                    .uri("/internal/v1/endpoints/{id}", endpointId(merchant))
                    .header("Idempotency-Key", idempotencyKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(mapOf("tenant_id" to merchant.tenantId, "url" to url, "secret" to secret))
                    .exchange { _, res -> res.statusCode.value() } ?: 0
            } catch (e: Exception) {
                0
            }
        when {
            status in 200..299 -> return
            status == 400 -> throw ApiProblem(HttpStatus.BAD_REQUEST, "WEBHOOK_URL_INVALID", "the webhook URL was refused")
            else -> throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "NOTIFICATIONS_UNAVAILABLE", "try again with a new Idempotency-Key")
        }
    }

    override fun webhook(id: String, merchant: Merchant, type: String, paymentId: String, body: String): Int = try {
        client
            .post()
            .uri("/internal/v1/webhooks")
            .header("Idempotency-Key", id)
            .contentType(MediaType.APPLICATION_JSON)
            .body(
                mapOf(
                    "id" to id,
                    "endpoint" to endpointId(merchant),
                    "type" to type,
                    "payment_id" to paymentId,
                    "body" to mapper.readTree(body),
                ),
            ).exchange { _, res -> res.statusCode.value() } ?: 0
    } catch (e: Exception) {
        0
    }
}
