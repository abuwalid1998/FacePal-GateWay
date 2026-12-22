package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.integrations.HealthProbe
import example.facepal.transactionengine.integrations.HttpHealthProbe
import example.facepal.transactionengine.integrations.IntegrationMonitor
import example.facepal.transactionengine.integrations.Probe
import example.facepal.transactionengine.payments.Payments
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Duration
import java.time.Instant
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/** A connector health check whose answers each test scripts. */
class ScriptedProbe : HealthProbe {
    var answer = Probe(true, 40)

    override fun tenants() = setOf("sbkc")

    override fun check(tenantId: String) = answer
}

/** Integration status (BRD IN-01 to IN-03, ADR-0029): measured by the engine, read through gateway-v1. */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class, IntegrationsTest.Probes::class)
class IntegrationsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
    @Autowired val probe: ScriptedProbe,
    @Autowired val monitor: IntegrationMonitor,
    @Autowired val jdbc: JdbcClient,
) {
    @TestConfiguration
    class Probes {
        @Bean
        @Primary
        fun scriptedProbe() = ScriptedProbe()
    }

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_integrations_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
            registry.add("transaction-engine.status-notices-file") { NOTICES.toString() }
        }

        /** FacePal's own status notices (platform/status/notices.yaml in a cluster). */
        val NOTICES: Path = Files.createTempFile("notices", ".yaml")
    }

    @BeforeEach
    fun reset() {
        bank.reset()
        probe.answer = Probe(true, 40)
        // Each test starts well clear of the windows the last one left behind.
        clock.advance(Duration.ofHours(1))
    }

    /** A payment from [payer]'s customer, driven until the bank has sent it to iBURAQ. */
    private fun sent(payer: String): String {
        clock.advance(Duration.ofSeconds(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to payer,
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to "87.50",
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        return pay
    }

    private fun answer(id: String, status: String, reason: String? = null) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "br-$id")
        contentType = MediaType.APPLICATION_JSON
        val body = mapOf("payment_id" to id, "status" to status, "reason_code" to reason).filterValues { it != null }
        content = mapper.writeValueAsString(body)
    }.andExpect { status { isNoContent() } }

    @Suppress("UNCHECKED_CAST")
    private fun status(bank: String): Map<String, Map<String, Any?>> {
        val page: Map<String, Any?> = mapper.readValue(
            mvc
                .get("/internal/gateway/v1/integrations/status") { header("X-FacePal-Tenant", bank) }
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString,
        )
        return (page["items"] as List<Map<String, Any?>>).associateBy { it["service"] as String }
    }

    private fun openIncidents(bank: String, service: String) =
        monitor.incidents(bank).filter { it["service"] == service && it["ended_at"] == null }

    @Test
    fun `IN-01 IN-02 a stopped connector turns red within 60 seconds, and green again`() {
        repeat(3) {
            monitor.runOnce()
            clock.advance(Duration.ofSeconds(30))
        }
        val healthy = status("sbkc")["connector"]!!
        assertEquals("OPERATIONAL", healthy["state"])
        assertEquals(40, healthy["latency_ms_p95"])
        assertEquals("0.0000", healthy["error_rate"])
        assertEquals(3, healthy["answers"])

        probe.answer = Probe(false, 2000)
        monitor.runOnce()
        clock.advance(Duration.ofSeconds(30))
        monitor.runOnce()
        assertEquals("DEGRADED", status("sbkc")["connector"]!!["state"], "failed heartbeats, but one succeeded within 60 seconds")
        clock.advance(Duration.ofSeconds(30))
        monitor.runOnce()
        val down = status("sbkc")["connector"]!!
        assertEquals("DOWN", down["state"])
        assertEquals("NO_HEARTBEAT", down["state_reason"])
        assertEquals(clock.instant().toString(), down["since"])
        val incident = openIncidents("sbkc", "connector").single()
        assertEquals("DOWN", incident["state"])

        probe.answer = Probe(true, 35)
        clock.advance(Duration.ofSeconds(30))
        monitor.runOnce()
        assertEquals("DEGRADED", status("sbkc")["connector"]!!["state"], "recent failures still count for 5 minutes")
        clock.advance(Duration.ofMinutes(6))
        monitor.runOnce()
        assertEquals("OPERATIONAL", status("sbkc")["connector"]!!["state"])
        assertEquals(emptyList<Any>(), openIncidents("sbkc", "connector"))
        val closed = monitor.incidents("sbkc").first { it["id"] == incident["id"] }
        assertEquals(clock.instant().toString(), closed["ended_at"])
    }

    @Test
    fun `IN-07 the connector shows when its connection's first certificate expires, also once it is down`() {
        val expires = Instant.parse("2027-03-01T00:00:00Z")
        probe.answer = Probe(true, 40, expires)
        monitor.runOnce()
        assertEquals(expires.toString(), status("sbkc")["connector"]!!["certificate_expires_at"])
        assertNull(status("sbkc")["iburaq"]!!["certificate_expires_at"])
        probe.answer = Probe(false, 2000)
        clock.advance(Duration.ofMinutes(2))
        monitor.runOnce()
        val down = status("sbkc")["connector"]!!
        assertEquals("DOWN", down["state"])
        assertEquals(expires.toString(), down["certificate_expires_at"])
    }

    @Test
    fun `IN-07 a heartbeat reads the certificates' end from the connection and the client's file`() {
        val dir = Files.createTempDirectory("probe")
        fun certificate(name: String, days: String) = File(dir.toFile(), "$name.p12").also { store ->
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val made = ProcessBuilder(
                keytool, "-genkeypair", "-alias", name, "-keyalg", "EC", "-dname", "CN=localhost", "-ext", "san=dns:localhost",
                "-validity", days, "-storetype", "PKCS12", "-keystore", store.path, "-storepass", "changeit",
            ).redirectErrorStream(true).start()
            check(made.waitFor() == 0) { made.inputStream.readAllBytes().decodeToString() }
        }
        val store = KeyStore.getInstance("PKCS12").apply {
            certificate("server", "20").inputStream().use { load(it, "changeit".toCharArray()) }
        }
        val keys = KeyManagerFactory.getInstance("PKIX").apply { init(store, "changeit".toCharArray()) }
        val trust = TrustManagerFactory.getInstance("PKIX").apply { init(store) }
        val tls = SSLContext.getInstance("TLS").apply { init(keys.keyManagers, trust.trustManagers, null) }
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(tls)
        server.createContext("/healthz") { it.sendResponseHeaders(200, -1) }
        server.start()
        try {
            val url = java.net.URI("https://localhost:${server.address.port}/healthz")
            // A trusted certificate is needed twice: as the trust anchor and as the server's own.
            val http = java.net.http.HttpClient.newBuilder().sslContext(tls).build()
            val seen = HttpHealthProbe(mapOf("sbka" to url), http).check("sbka")
            val end = (store.getCertificate("server") as java.security.cert.X509Certificate).notAfter.toInstant()
            assertEquals(true to end, seen.ok to seen.certificateExpiresAt)
            val pem = dir.resolve("client.crt")
            val client = KeyStore.getInstance("PKCS12")
                .apply { certificate("client", "5").inputStream().use { load(it, "changeit".toCharArray()) } }.getCertificate("client")
            Files.writeString(
                pem,
                "-----BEGIN CERTIFICATE-----\n${java.util.Base64.getMimeEncoder().encodeToString(
                    client.encoded,
                )}\n-----END CERTIFICATE-----\n",
            )
            val sooner = HttpHealthProbe(mapOf("sbka" to url), http, clientCertificateExpiry = { HttpHealthProbe.pemExpiry(pem) })
            assertEquals((client as java.security.cert.X509Certificate).notAfter.toInstant(), sooner.check("sbka").certificateExpiresAt)
            assertNull(HttpHealthProbe.pemExpiry(dir.resolve("missing.crt")))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `IN-01 iBURAQ is measured from the pacs002 flow, and a missing answer turns it red`() {
        val credited = sent("sbkb")
        clock.advance(Duration.ofMillis(2400))
        answer(credited, "CREDITED")
        monitor.evaluate("sbkb")
        val ok = status("sbkb")["iburaq"]!!
        assertEquals("OPERATIONAL", ok["state"])
        assertEquals(1, ok["answers"])
        assertEquals(2400, ok["latency_ms_p95"])
        assertEquals(0, ok["unknown_count"])
        assertNull(status("sbkb")["connector"], "sbkb has no connector health check")

        clock.advance(Duration.ofMinutes(6))
        val waiting = sent("sbkb")
        clock.advance(Duration.ofSeconds(5))
        monitor.evaluate("sbkb")
        assertEquals("OPERATIONAL", status("sbkb")["iburaq"]!!["state"], "the 10-second answer is not due yet")
        clock.advance(Duration.ofSeconds(10))
        monitor.evaluate("sbkb")
        val down = status("sbkb")["iburaq"]!!
        assertEquals("DOWN", down["state"])
        assertEquals("NO_PACS002", down["state_reason"])
        assertEquals(1, openIncidents("sbkb", "iburaq").size)

        answer(waiting, "CREDITED")
        monitor.evaluate("sbkb")
        val late = status("sbkb")["iburaq"]!!
        assertEquals("DEGRADED", late["state"], "the answer came, but 15 seconds after sending")
        assertEquals("SLOW", late["state_reason"])
        assertEquals("DEGRADED", openIncidents("sbkb", "iburaq").single()["state"], "the same incident, now degraded")
    }

    @Test
    fun `IN-01 iBURAQ is degraded when more than 5 percent of at least 20 answers are rejects`() {
        repeat(20) { i ->
            val id = sent("sbka")
            if (i < 2) answer(id, "REJECTED", "AB05") else answer(id, "CREDITED")
        }
        monitor.evaluate("sbka")
        val s = status("sbka")["iburaq"]!!
        assertEquals("DEGRADED", s["state"])
        assertEquals("REJECT_RATE", s["state_reason"])
        assertEquals("0.1000", s["error_rate"])
        assertEquals(20, s["answers"])
        assertEquals("DEGRADED", monitor.incidents("sbka").first()["state"])
    }

    @Test
    fun `IN-01 a quiet bank is operational, not down, and the first read needs no monitor run`() {
        jdbc.sql("DELETE FROM integration_status WHERE tenant_id = 'sbkc'").update()
        jdbc.sql("DELETE FROM integration_checks WHERE tenant_id = 'sbkc'").update()
        val s = status("sbkc")
        assertEquals(setOf("iburaq"), s.keys, "no heartbeat yet, so the connector is not reported")
        assertEquals("OPERATIONAL", s["iburaq"]!!["state"])
        assertEquals(0, s["iburaq"]!!["answers"])
        assertEquals("0.0000", s["iburaq"]!!["error_rate"])
    }

    @Test
    fun `IN-01 a FacePal status notice for the bank is on its integration status page beside what was measured`() {
        Files.writeString(NOTICES, "notices: []")
        assertThat(status("sbka")).doesNotContainKey("facepal")
        val since = clock.instant().minusSeconds(60)
        Files.writeString(
            NOTICES,
            "notices:\n  - { id: ntc-it, state: DEGRADED, since: $since, banks: [sbka] }\n",
        )
        val row = status("sbka")["facepal"]!!
        assertThat(row["state"]).isEqualTo("DEGRADED")
        assertThat(row["since"]).isEqualTo(since.toString())
        assertThat(status("sbkb")).doesNotContainKey("facepal")
        assertThat(status("sbka")).containsKey("iburaq")
        Files.writeString(NOTICES, "notices: []")
    }

    @Test
    fun `the 95th percentile is nearest-rank and the error rate a decimal string`() {
        assertEquals(95, IntegrationMonitor.p95((1L..100L).toList()))
        assertEquals(7, IntegrationMonitor.p95(listOf(7)))
        assertNull(IntegrationMonitor.p95(emptyList()))
        assertEquals("0.0333", IntegrationMonitor.rate(1, 30))
        assertEquals("1.0000", IntegrationMonitor.rate(4, 4))
        assertEquals("0.0000", IntegrationMonitor.rate(0, 0))
    }

    private fun change(
        bank: String,
        service: String,
        version: Int,
        settings: Map<String, String>,
        key: String = UUID.randomUUID().toString(),
    ) = mvc.put("/internal/gateway/v1/integrations/$service/settings") {
        header("X-FacePal-Tenant", bank)
        header("Idempotency-Key", key)
        header("X-FacePal-Actor-Sub", "u_eng_1")
        header("X-FacePal-Checker-Sub", "u_eng_2")
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("version" to version, "settings" to settings))
    }

    private fun read(bank: String, path: String) = mvc.get("/internal/gateway/v1/integrations/$path") { header("X-FacePal-Tenant", bank) }

    private val iburaq = mapOf("participant_id" to "PS-0077", "bank_bic" to "SBKBPS22")

    @Test
    fun `IN-04 an approved change is in force at once, and the monitor works with the new limits`() {
        read("sbkc", "iburaq/settings").andExpect {
            jsonPath("$.version") { value(0) }
            jsonPath("$.settings.participant_id") { doesNotExist() }
            jsonPath("$.fields[?(@.name=='slow_after_seconds')].default") { value("10") }
            jsonPath("$.fields[?(@.name=='slow_after_seconds')].applied") { value(true) }
            jsonPath("$.testable") { value(true) }
        }
        val late = sent("sbkc")
        clock.advance(Duration.ofSeconds(14))
        answer(late, "CREDITED")
        monitor.evaluate("sbkc")
        assertEquals("SLOW", status("sbkc")["iburaq"]!!["state_reason"])

        change("sbkc", "iburaq", 0, iburaq + ("slow_after_seconds" to "20")).andExpect {
            status { isOk() }
            jsonPath("$.version") { value(1) }
            jsonPath("$.settings.slow_after_seconds") { value("20") }
        }
        monitor.evaluate("sbkc")
        assertEquals("OPERATIONAL", status("sbkc")["iburaq"]!!["state"], "14 seconds is no longer slow for this bank")
    }

    @Test
    fun `IN-04 a change without a second person, with a wrong value or from an old version is refused`() {
        mvc.put("/internal/gateway/v1/integrations/iburaq/settings") {
            header("X-FacePal-Tenant", "sbka")
            header("Idempotency-Key", "in04-solo")
            header("X-FacePal-Actor-Sub", "u_eng_1")
            contentType = MediaType.APPLICATION_JSON
            content = """{"version":0,"settings":{}}"""
        }.andExpect {
            status { isForbidden() }
            jsonPath("$.code") { value("CHECKER_REQUIRED") }
        }
        listOf(
            mapOf("participant_id" to "PS-1"),
            iburaq + ("bank_bic" to "not a bic"),
            iburaq + ("slow_after_seconds" to "0"),
            iburaq + ("answer_expected_seconds" to "1.5"),
            iburaq + ("made_up" to "x"),
        ).forEach {
            change("sbka", "iburaq", 0, it).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_SETTINGS") }
            }
        }
        read("sbka", "iburaq/settings").andExpect { jsonPath("$.version") { value(0) } }
        change("sbka", "iburaq", 0, iburaq, key = "in04-one").andExpect { jsonPath("$.version") { value(1) } }
        change("sbka", "iburaq", 0, iburaq, key = "in04-one").andExpect { jsonPath("$.version") { value(1) } } // the same request again
        change("sbka", "iburaq", 0, iburaq).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("VERSION_CHANGED") }
        }
        change("sbka", "weather", 0, iburaq).andExpect { status { isNotFound() } }
    }

    @Test
    fun `IN-05 every version is kept with who made and approved it, and a rollback is a new version`() {
        listOf("5.00", "7.00", "5.00").forEachIndexed { i, amount ->
            change("sbkb", "liquidity", i, mapOf("threshold_amount" to amount, "threshold_currency" to "ILS")).andExpect {
                status { isOk() }
            }
        }
        val first = mapper.readTree(read("sbkb", "liquidity/settings/history?limit=2").andReturn().response.contentAsString)
        assertEquals(listOf("5.00", "7.00"), first["items"].map { it["settings"]["threshold_amount"].asText() })
        assertEquals("u_eng_1" to "u_eng_2", first["items"][0]["changed_by"].asText() to first["items"][0]["approved_by"].asText())
        read("sbkb", "liquidity/settings/history?limit=2&cursor=${first["next_cursor"].asText()}").andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].version") { value(1) }
        }
        read("sbka", "liquidity/settings/history").andExpect { jsonPath("$.items.length()") { value(0) } } // another bank's stay its own
    }

    @Test
    fun `IN-06 a secret pasted into the form is refused and named, never stored or echoed`() {
        val secret = "client_secret=" + UUID.randomUUID()
        val body = change("sbkb", "reconciliation", 0, mapOf("file_reference" to secret)).andExpect { status { isBadRequest() } }
            .andReturn().response.contentAsString
        assertTrue("file_reference looks like a secret" in body, body)
        assertTrue(secret !in body)
        change("sbkb", "gateway", 0, mapOf("environment" to "sandbox", "certificate_reference" to "vault:pki/sbkb")).andExpect {
            status { isBadRequest() } // nobody owns it and nobody knows when it ends
        }
    }

    @Test
    fun `IN-07 the expiry of each key the bank wrote down goes with the status, without its reference`() {
        val held = mapOf(
            "environment" to "sandbox",
            "client_credentials_reference" to "vault:kv/sbkb/dashboard",
            "client_credentials_owner" to "Bank IT",
            "client_credentials_expires_on" to "2027-03-31",
        )
        change("sbkb", "gateway", 0, held).andExpect { status { isOk() } }
        val r = read("sbkb", "status").andExpect {
            jsonPath("$.expiries[0].name") { value("client_credentials") }
            jsonPath("$.expiries[0].expires_at") { value("2027-03-31T00:00:00Z") }
        }
        assertTrue("vault:kv" !in r.andReturn().response.contentAsString)
    }

    @Test
    fun `IN-04 the connection test is a heartbeat now, and says when there is nothing to test`() {
        probe.answer = Probe(true, 41)
        read("sbkc", "iburaq/connection").andExpect {
            jsonPath("$.ok") { value(true) }
            jsonPath("$.latency_ms") { value(41) }
            jsonPath("$.checked") { value("connector") }
        }
        probe.answer = Probe(false, 2000)
        read("sbkc", "gateway/connection").andExpect { jsonPath("$.ok") { value(false) } }
        read("sbkc", "idplus/connection").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_TESTABLE") }
        }
    }
}
