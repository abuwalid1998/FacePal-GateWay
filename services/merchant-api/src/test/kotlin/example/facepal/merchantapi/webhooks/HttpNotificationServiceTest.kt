package example.facepal.merchantapi.webhooks

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.registry.Merchant
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.web.client.RestClient
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class HttpNotificationServiceTest {
    private val mapper = ObjectMapper()
    private val merchant = Merchant("mer_001", "sbka", "Cafe", "ACTIVE", "https://merchant.example/hooks")
    private val seen = CopyOnWriteArrayList<Triple<String, String?, Map<*, *>>>()
    private var answer = 200
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val body = mapper.readValue(ex.requestBody.readAllBytes(), Map::class.java)
                seen += Triple("${ex.requestMethod} ${ex.requestURI.path}", ex.requestHeaders.getFirst("Idempotency-Key"), body)
                ex.sendResponseHeaders(answer, -1)
                ex.close()
            }
            start()
        }
    private val client = HttpNotificationService(RestClient.create("http://127.0.0.1:${server.address.port}"), mapper)

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun `an endpoint is registered with its secret and a refused URL is the merchant's to fix`() {
        client.putEndpoint(merchant, "https://merchant.example/hooks", "whsec_x", "keys:mer_001:k1")
        val (call, key, body) = seen.single()
        assertEquals("PUT /internal/v1/endpoints/merchant:mer_001", call)
        assertEquals("keys:mer_001:k1", key)
        assertEquals(mapOf("tenant_id" to "sbka", "url" to "https://merchant.example/hooks", "secret" to "whsec_x"), body)
        answer = 400
        assertEquals("WEBHOOK_URL_INVALID", assertThrows<ApiProblem> { client.putEndpoint(merchant, "https://x", "s", "k2") }.code)
        answer = 500
        assertEquals("NOTIFICATIONS_UNAVAILABLE", assertThrows<ApiProblem> { client.putEndpoint(merchant, "https://x", "s", "k3") }.code)
    }

    @Test
    fun `a webhook is handed over with the event ID as Idempotency-Key and the body as JSON`() {
        answer = 202
        val status = client.webhook("evt_1", merchant, "merchant.credited", "pay_1", """{"id":"evt_1","amount":"87.50"}""")
        assertEquals(202, status)
        val (call, key, body) = seen.single()
        assertEquals("POST /internal/v1/webhooks", call)
        assertEquals("evt_1", key)
        assertEquals("merchant:mer_001", body["endpoint"])
        assertEquals(mapOf("id" to "evt_1", "amount" to "87.50"), body["body"])
        server.stop(0)
        assertEquals(0, client.webhook("evt_2", merchant, "merchant.credited", "pay_1", "{}"), "nothing answered")
    }
}
