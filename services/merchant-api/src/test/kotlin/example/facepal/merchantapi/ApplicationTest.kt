package example.facepal.merchantapi

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.data.LocalPostgres
import example.facepal.kit.ApiProblem
import example.facepal.merchantapi.downstream.Answer
import example.facepal.merchantapi.downstream.EngineService
import example.facepal.merchantapi.downstream.PaymentRequestService
import example.facepal.merchantapi.registry.Merchant
import example.facepal.merchantapi.webhooks.NotificationService
import example.facepal.merchantapi.webhooks.Webhooks
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class TestClock(var now: Instant) : Clock() {
    override fun getZone() = ZoneOffset.UTC

    override fun withZone(zone: java.time.ZoneId?) = this

    override fun instant() = now

    fun advance(d: Duration) {
        now = now.plus(d)
    }
}

/** The payment request service as the merchant API sees it; records every call. */
class FakeRequests(private val clock: Clock) : PaymentRequestService {
    data class Call(val kind: String, val tenant: String?, val key: String?, val body: Map<String, Any?>?)

    val calls = CopyOnWriteArrayList<Call>()
    var onGet: (String) -> Answer = { Answer(200, """{"status":"CREATED"}""") }
    var onCancel: (String) -> Answer = { Answer(200, """{"status":"CANCELLED"}""") }

    override fun create(tenantId: String, idempotencyKey: String, body: Map<String, Any?>): Answer {
        calls += Call("create", tenantId, idempotencyKey, body)
        val pay = Ids.new("pay", clock.instant())
        val rq = Ids.withPrefix(pay, "rq")
        val expires = clock.instant().plusSeconds(120)
        val url = "https://pay.facepal.example/r/$rq?sig=x"
        return Answer(
            201,
            """{"id":"$rq","payment_id":"$pay","status":"CREATED","amount":"${body["amount"]}","currency":"${body["currency"]}",""" +
                """"link":{"url":"$url","jws":"x"},"qr_payload":"$url","ndef_uri":"$url","expires_at":"$expires"}""",
        )
    }

    override fun get(requestId: String): Answer {
        calls += Call("get", null, null, null)
        return onGet(requestId)
    }

    override fun cancel(tenantId: String, requestId: String, idempotencyKey: String): Answer {
        calls += Call("cancel", tenantId, idempotencyKey, null)
        return onCancel(requestId)
    }
}

class FakeEngine : EngineService {
    val calls = CopyOnWriteArrayList<Pair<String, Map<String, Any?>>>()
    var answer: (Map<String, Any?>) -> Answer = {
        Answer(
            201,
            """{"id":"rf_01JF8Q2K9D4X7M5N3P2R6S8T0B","payment_id":"${it["payment_id"]}","status":"PENDING","amount":"${it["amount"]}","currency":"ILS"}""",
        )
    }

    override fun refund(idempotencyKey: String, body: Map<String, Any?>): Answer {
        calls += idempotencyKey to body
        return answer(body)
    }
}

/** The notification service as the merchant API sees it; records endpoints and hand-offs. */
class FakeNotifications : NotificationService {
    data class Endpoint(val tenantId: String, val url: String, val secret: String, val key: String)

    data class HandedOff(val id: String, val endpoint: String, val type: String, val paymentId: String, val body: String)

    val endpoints = java.util.concurrent.ConcurrentHashMap<String, Endpoint>()
    val handedOff = CopyOnWriteArrayList<HandedOff>()
    var status = 202
    var down = false

    override fun putEndpoint(merchant: Merchant, url: String, secret: String, idempotencyKey: String) {
        if (down) throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "NOTIFICATIONS_UNAVAILABLE", "down")
        endpoints["merchant:${merchant.id}"] = Endpoint(merchant.tenantId, url, secret, idempotencyKey)
    }

    override fun webhook(id: String, merchant: Merchant, type: String, paymentId: String, body: String): Int {
        handedOff += HandedOff(id, "merchant:${merchant.id}", type, paymentId, body)
        return status
    }
}

@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "merchant-api.worker.enabled=false"])
@AutoConfigureMockMvc
class ApplicationTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val requests: FakeRequests,
    @Autowired val engine: FakeEngine,
    @Autowired val notifications: FakeNotifications,
    @Autowired val webhooks: Webhooks,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "merchant_api_test")
            val root = System.getProperty("facepal.root")
            registry.add("merchant-api.tenants-dir") { File(root, "tenants").path }
            registry.add("merchant-api.seed-merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun testClock() = TestClock(Instant.parse("2026-12-09T10:00:00Z"))

        @Bean
        @Primary
        fun fakeRequests(clock: TestClock) = FakeRequests(clock)

        @Bean
        @Primary
        fun fakeEngine() = FakeEngine()

        @Bean
        @Primary
        fun fakeNotifications() = FakeNotifications()
    }

    @BeforeEach
    fun setUp() {
        requests.calls.clear()
        engine.calls.clear()
        notifications.handedOff.clear()
        notifications.status = 202
        notifications.down = false
        // Deliveries other tests left pending would be handed off by deliverAll().
        jdbc.sql("UPDATE webhook_deliveries SET status = 'HANDED_OFF' WHERE status = 'PENDING'").update()
        keys("mer_001", "https://merchant.example/hooks")
    }

    fun keys(merchant: String, url: String, key: String = UUID.randomUUID().toString()): Map<String, Any?> {
        val body =
            mvc
                .post("/internal/v1/sandbox/merchants/$merchant/keys") {
                    header("Idempotency-Key", key)
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"webhook_url":"$url"}"""
                }.andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return mapper.readValue(body, Map::class.java) as Map<String, Any?>
    }

    fun MockHttpServletRequestDsl.asMerchant(client: String = "mer.sbka.mer_001", tenant: String = "sbka", caller: String = "merchant") {
        header("X-FacePal-Tenant", tenant)
        header("X-FacePal-Caller", caller)
        header("X-FacePal-Client", client)
    }

    fun create(
        key: String = UUID.randomUUID().toString(),
        terminal: String = "term_001_01",
        client: String = "mer.sbka.mer_001",
    ): ResultActionsDsl = mvc.post("/v1/payment-requests") {
        asMerchant(client)
        header("Idempotency-Key", key)
        contentType = MediaType.APPLICATION_JSON
        content = """{"terminal_id":"$terminal","amount":"87.50","currency":"ILS","order_reference":"ORD-1"}"""
    }

    fun created(): Pair<String, String> {
        val body = create().andExpect { status { isCreated() } }.andReturn().response.contentAsString
        val node = mapper.readTree(body)
        return node["id"].asText() to node["payment_id"].asText()
    }

    fun fact(
        rq: String,
        pay: String,
        seq: Int,
        status: String,
        pos: String,
        kind: String = "PAYMENT_STATUS",
        extra: Map<String, Any?> = emptyMap(),
    ): ResultActionsDsl {
        val id = Ids.new("ntf", clock.instant())
        val body =
            mapOf(
                "id" to id,
                "kind" to kind,
                "payment_id" to pay,
                "request_id" to rq,
                "merchant_id" to "mer_001",
                "merchant_tenant_id" to "sbka",
                "seq" to seq,
                "status" to status,
                "pos_result" to pos,
                "end_to_end_id" to "FPL20261209100000ABCDEFGHJKMNPQRS",
                "amount" to "87.50",
                "currency" to "ILS",
                "order_reference" to "ORD-1",
                "occurred_at" to clock.instant().toString(),
            ) + extra
        return mvc.post("/internal/v1/payment-events") {
            header("Idempotency-Key", id)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }
    }

    fun result(rq: String, wait: Int = 0, client: String = "mer.sbka.mer_001"): ResultActionsDsl =
        mvc.get("/v1/payment-requests/$rq/result?wait=$wait") {
            asMerchant(client)
        }

    fun deliveries(pay: String): List<Pair<String, String>> = jdbc
        .sql("SELECT event_type, status FROM webhook_deliveries WHERE payment_id = :p ORDER BY created_at, id")
        .param("p", pay)
        .query { rs, _ -> rs.getString(1) to rs.getString(2) }
        .list()

    fun deliverAll() {
        for (id in webhooks.due()) webhooks.deliver(id)
    }

    @Test
    fun `sandbox keys register the client and hand the webhook secret to the notification service only`() {
        notifications.down = true
        mvc
            .post("/internal/v1/sandbox/merchants/mer_004/keys") {
                header("Idempotency-Key", "issue-1")
                contentType = MediaType.APPLICATION_JSON
                content = """{"webhook_url":"https://bookshop.example/hooks"}"""
            }.andExpect {
                status { isServiceUnavailable() }
                jsonPath("$.code") { value("NOTIFICATIONS_UNAVAILABLE") }
            }
        notifications.down = false
        val k = keys("mer_004", "https://bookshop.example/hooks", key = "issue-1") // nothing was kept: the same key works
        assertEquals("mer.sbka.mer_004", k["client_id"])
        assertTrue((k["webhook_secret"] as String).matches(Regex("^whsec_[0-9a-f]{64}$")))
        assertEquals(
            FakeNotifications.Endpoint("sbka", "https://bookshop.example/hooks", k["webhook_secret"] as String, "keys:mer_004:issue-1"),
            notifications.endpoints["merchant:mer_004"],
        )
        mvc
            .post("/internal/v1/sandbox/merchants/mer_004/keys") {
                header("Idempotency-Key", "issue-1")
                contentType = MediaType.APPLICATION_JSON
                content = """{"webhook_url":"https://bookshop.example/hooks"}"""
            }.andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("KEYS_ALREADY_ISSUED") }
            }
        val columns =
            jdbc
                .sql("SELECT column_name FROM information_schema.columns WHERE table_name = 'merchants'")
                .query(String::class.java)
                .list()
        assertTrue(columns.none { "secret" in it }, "no webhook secret is kept here: $columns")
        for (bad in listOf("http://bookshop.example/hooks", "https://user:pw@bookshop.example/h", "not a url")) {
            mvc
                .post("/internal/v1/sandbox/merchants/mer_004/keys") {
                    header("Idempotency-Key", UUID.randomUUID().toString())
                    contentType = MediaType.APPLICATION_JSON
                    content = mapper.writeValueAsString(mapOf("webhook_url" to bad))
                }.andExpect { status { isBadRequest() } }
        }
    }

    @Test
    fun `a sandbox terminal certificate lets the terminal act for itself only`() {
        val subject = "CN=term_001_02.mer_001.sbka.sandbox"
        fun register(terminal: String, body: String) = mvc.post("/internal/v1/sandbox/terminals/$terminal/certificates") {
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = body
        }
        register("term_001_02", """{"subject":"$subject"}""").andExpect {
            status { isCreated() }
            jsonPath("$.terminal_id") { value("term_001_02") }
            jsonPath("$.merchant_id") { value("mer_001") }
        }
        register("term_001_02", """{"subject":"$subject"}""").andExpect { status { isCreated() } } // the same again is fine
        register("term_001_01", """{"subject":"$subject"}""").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SUBJECT_TAKEN") }
        }
        register("term_404", """{"subject":"CN=x"}""").andExpect { status { isNotFound() } }
        register("term_001_02", """{"subject":""}""").andExpect { status { isBadRequest() } }
        register("term_001_02", """{"subject":"CN=y","extra":1}""").andExpect { status { isBadRequest() } }

        mvc.get("/v1/terminals") { asMerchant(caller = "mtls", client = subject) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value("term_001_02") }
        }
        mvc.post("/v1/payment-requests") {
            asMerchant(caller = "mtls", client = subject)
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"terminal_id":"term_001_01","amount":"87.50","currency":"ILS"}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("TERMINAL_MISMATCH") }
        }
    }

    @Test
    fun `only a registered merchant credential of the same bank gets in`() {
        create(client = "mer.sbka.nobody").andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("MERCHANT_UNKNOWN") }
        }
        mvc.get("/v1/terminals") { asMerchant(tenant = "sbkb") }.andExpect { status { isForbidden() } }
        mvc.get("/v1/terminals") { asMerchant(caller = "oauth", client = "sbka-dashboard") }.andExpect { status { isForbidden() } }
        mvc.get("/v1/terminals") { asMerchant() }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].id") { value("term_001_01") }
            jsonPath("$.items[0].status") { value("ACTIVE") }
        }
    }

    @Test
    fun `a request is created in the merchant's bank with a per-merchant key, once per key`() {
        create(terminal = "term_002_01").andExpect {
            status { isUnprocessableEntity() }
            jsonPath("$.code") { value("TERMINAL_UNKNOWN") }
        }
        val first =
            create(key = "order-1")
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.status") { value("CREATED") }
                    jsonPath("$.amount") { value("87.50") }
                    jsonPath("$.link_url") { exists() }
                    jsonPath("$.qr_payload") { exists() }
                    jsonPath("$.expires_at") { exists() }
                }.andReturn()
                .response.contentAsString
        val again = create(key = "order-1").andReturn().response.contentAsString
        assertEquals(first, again)
        val call = requests.calls.single { it.kind == "create" }
        assertEquals("sbka", call.tenant)
        assertEquals("mer:mer_001:order-1", call.key)
        assertEquals("mer_001", call.body!!["merchant_id"])
        assertEquals("ORD-1", call.body!!["order_reference"])
    }

    @Test
    fun `the long-poll answers as soon as the payment is credited and ignores old or repeated facts`() {
        val (rq, pay) = created()
        result(rq).andExpect {
            status { isOk() }
            jsonPath("$.pos_result") { value("WAITING") }
        }
        val pool = Executors.newSingleThreadExecutor()
        val started = System.nanoTime()
        val poll = pool.submit<String> { result(rq, wait = 20).andReturn().response.contentAsString }
        Thread.sleep(300)
        fact(rq, pay, 2, "SUBMITTED", "PENDING").andExpect { status { isNoContent() } }
        fact(rq, pay, 4, "CREDITED", "APPROVED").andExpect { status { isNoContent() } }
        val answer = mapper.readTree(poll.get(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(5), "woke on the fact, not at the deadline")
        assertEquals("APPROVED", answer["pos_result"].asText())
        assertEquals("CREDITED", answer["status"].asText())
        assertEquals("FPL20261209100000ABCDEFGHJKMNPQRS", answer["end_to_end_id"].asText())

        fact(rq, pay, 3, "SENT", "PENDING") // late: older than what is known
        result(rq).andExpect { jsonPath("$.status") { value("CREDITED") } }
        keys("mer_004", "https://bookshop.example/hooks")
        result(rq, client = "mer.sbka.mer_004").andExpect { status { isNotFound() } } // another merchant of the same bank
        result(rq, wait = 31).andExpect { status { isBadRequest() } }
    }

    @Test
    fun `payment final tells the merchant FacePal's fee, and no other webhook carries one`() {
        val (rq, pay) = created()
        fact(rq, pay, 4, "CREDITED", "APPROVED").andExpect { status { isNoContent() } }
        fact(rq, pay, 5, "FINAL", "APPROVED", extra = mapOf("fee" to "0.88")).andExpect { status { isNoContent() } }
        val bodies =
            jdbc
                .sql("SELECT event_type, body FROM webhook_deliveries WHERE payment_id = :p")
                .param("p", pay)
                .query { rs, _ -> rs.getString(1) to mapper.readTree(rs.getString(2)) }
                .list()
                .toMap()
        assertEquals("0.88", bodies.getValue("payment.final")["fee"].asText())
        assertEquals("87.50", bodies.getValue("payment.final")["amount"].asText())
        assertTrue(!bodies.getValue("merchant.credited").has("fee"))
    }

    @Test
    fun `merchant credited is handed to the notification service, retried until it is taken`() {
        val (rq, pay) = created()
        fact(rq, pay, 4, "CREDITED", "APPROVED")
        assertEquals(listOf("merchant.credited" to "PENDING"), deliveries(pay))
        notifications.status = 503
        deliverAll()
        assertEquals(1, notifications.handedOff.size)
        deliverAll() // not due yet
        assertEquals(1, notifications.handedOff.size)
        clock.advance(Duration.ofHours(6))
        notifications.status = 0 // nothing answered
        deliverAll()
        assertEquals(listOf("merchant.credited" to "PENDING"), deliveries(pay), "a hand-off is never given up")
        clock.advance(Duration.ofMinutes(5))
        notifications.status = 202
        deliverAll()
        assertEquals(listOf("merchant.credited" to "HANDED_OFF"), deliveries(pay))
        val (a, _, c) = notifications.handedOff
        assertEquals(a, c, "the same event ID and bytes on every attempt")
        assertEquals("merchant:mer_001", c.endpoint)
        assertEquals("merchant.credited", c.type)
        assertEquals(pay, c.paymentId)
        val event = mapper.readTree(c.body)
        assertEquals(c.id, event["id"].asText())
        assertEquals("merchant.credited", event["type"].asText())
        assertEquals(pay, event["payment_id"].asText())
        assertEquals(rq, event["request_id"].asText())
        assertEquals("87.50", event["amount"].asText())
        assertTrue(event["id"].asText().startsWith("evt_"))

        val (rq2, pay2) = created()
        fact(rq2, pay2, 4, "CREDITED", "APPROVED")
        notifications.status = 404 // an endpoint registered before stage N
        deliverAll()
        assertEquals(listOf("merchant.credited" to "REFUSED"), deliveries(pay2))
        clock.advance(Duration.ofHours(1))
        deliverAll()
        assertEquals(4, notifications.handedOff.size, "a refused hand-off is not retried")
    }

    @Test
    fun `cancelling before approval closes the request and tells the merchant`() {
        val (rq, pay) = created()
        mvc
            .post("/v1/payment-requests/$rq/cancellations") {
                asMerchant()
                header("Idempotency-Key", "cancel-1")
            }.andExpect {
                status { isOk() }
                jsonPath("$.status") { value("CANCELLED") }
                jsonPath("$.pos_result") { value("CANCELLED") }
            }
        assertEquals("mer:mer_001:cancel-1", requests.calls.single { it.kind == "cancel" }.key)
        assertEquals(listOf("payment.cancelled" to "PENDING"), deliveries(pay))

        val (rq2, _) = created()
        requests.onCancel = { Answer(409, """{"code":"REQUEST_NOT_PENDING","detail":"the request is authorised"}""") }
        mvc
            .post("/v1/payment-requests/$rq2/cancellations") {
                asMerchant()
                header("Idempotency-Key", "cancel-2")
            }.andExpect {
                status { isConflict() }
                jsonPath("$.code") { value("REQUEST_NOT_PENDING") }
            }
        requests.onCancel = { Answer(200, """{"status":"CANCELLED"}""") }
    }

    @Test
    fun `a request nobody approved expires after its 120 seconds`() {
        val (rq, pay) = created()
        clock.advance(Duration.ofSeconds(121))
        requests.onGet = { Answer(410, """{"code":"EXPIRED"}""") }
        result(rq).andExpect {
            jsonPath("$.status") { value("EXPIRED") }
            jsonPath("$.pos_result") { value("EXPIRED") }
        }
        assertEquals(listOf("payment.expired" to "PENDING"), deliveries(pay))
        requests.onGet = { Answer(200, """{"status":"CREATED"}""") }
    }

    @Test
    fun `refunds go to the engine for this merchant and refund created reaches the merchant`() {
        val (rq, pay) = created()
        mvc
            .post("/v1/refunds") {
                asMerchant()
                header("Idempotency-Key", "refund-1")
                contentType = MediaType.APPLICATION_JSON
                content = """{"payment_id":"$pay","amount":"30.00","currency":"ILS","reason":"returned item"}"""
            }.andExpect {
                status { isCreated() }
                jsonPath("$.status") { value("PENDING") }
            }
        val (key, body) = engine.calls.single()
        assertEquals("mer:mer_001:refund-1", key)
        assertEquals("mer_001", body["merchant_id"])
        assertEquals("sbka", body["merchant_tenant_id"])

        engine.answer = { Answer(422, """{"code":"REFUND_EXCEEDS_PAYMENT","detail":"at most 57.50 is left"}""") }
        mvc
            .post("/v1/refunds") {
                asMerchant()
                header("Idempotency-Key", "refund-2")
                contentType = MediaType.APPLICATION_JSON
                content = """{"payment_id":"$pay","amount":"60.00","currency":"ILS"}"""
            }.andExpect {
                status { isUnprocessableEntity() }
                jsonPath("$.code") { value("REFUND_EXCEEDS_PAYMENT") }
            }
        engine.answer = FakeEngine().answer

        fact(rq, pay, 4, "CREDITED", "APPROVED", kind = "REFUND_CREATED", extra = mapOf("refund_id" to "rf_X", "refund_amount" to "30.00"))
        deliverAll()
        val event = mapper.readTree(notifications.handedOff.single().body)
        assertEquals("refund.created", event["type"].asText())
        assertEquals("rf_X", event["refund_id"].asText())
        assertEquals("30.00", event["amount"].asText())
    }

    @Test
    fun `facts are applied once`() {
        val (rq, pay) = created()
        val id = Ids.new("ntf", clock.instant())
        val body =
            mapOf(
                "id" to id,
                "kind" to "PAYMENT_STATUS",
                "payment_id" to pay,
                "request_id" to rq,
                "merchant_id" to "mer_001",
                "merchant_tenant_id" to "sbka",
                "seq" to 4,
                "status" to "CREDITED",
                "pos_result" to "APPROVED",
                "amount" to "87.50",
                "currency" to "ILS",
                "occurred_at" to clock.instant().toString(),
            )
        repeat(2) {
            mvc
                .post("/internal/v1/payment-events") {
                    header("Idempotency-Key", id)
                    contentType = MediaType.APPLICATION_JSON
                    content = mapper.writeValueAsString(body)
                }.andExpect { status { isNoContent() } }
        }
        assertEquals(1, deliveries(pay).size)
    }

    @Test
    fun `health and readiness probes are up`() {
        mvc.get("/actuator/health/readiness").andExpect { status { isOk() } }
        mvc.get("/actuator/health/liveness").andExpect { status { isOk() } }
    }
}
