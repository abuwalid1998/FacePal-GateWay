package example.facepal.kit.workload

import example.facepal.kit.KitTestApp
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.ssl.DefaultSslBundleRegistry
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.pem.PemSslStoreBundle
import org.springframework.boot.ssl.pem.PemSslStoreDetails
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalManagementPort
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.http.HttpMethod
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.io.IOException
import java.net.URI
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.X509Certificate
import java.time.Duration
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext

@RestController
class WorkloadTestController {
    @GetMapping("/internal/v1/payments")
    fun payments() = mapOf("ok" to true)

    @GetMapping("/internal/v1/bank-results")
    fun bankResults() = mapOf("ok" to true)

    @GetMapping("/internal/v1/not-in-the-file")
    fun unlisted() = mapOf("ok" to true)
}

/** ADR-0052, finding W4-07: the API port of a service that has its SVID. */
@SpringBootTest(
    classes = [KitTestApp::class],
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0", "spring.ssl.bundle.watch.file.quiet-period=100ms"],
)
class WorkloadTlsTest {
    companion object {
        private const val TD = "spiffe://facepal.local"
        val pki = TestPki()
        val dir: Path = Files.createTempDirectory("workload")
        val runner = pki.svid("$TD/ns/e2e/sa/e2e-runner")

        @JvmStatic
        @DynamicPropertySource
        fun props(r: DynamicPropertyRegistry) {
            pki.write(dir, pki.svid("$TD/ns/cell-01/sa/transaction-engine"))
            r.add("facepal.workload.tls-dir") { dir.toString() }
            r.add("facepal.workload.test-callers") { runner.id }
        }
    }

    @LocalServerPort
    var port = 0

    @LocalManagementPort
    var managementPort = 0

    @Autowired
    lateinit var tls: WorkloadTls

    private fun get(path: String, ctx: SSLContext): Pair<Int, String> {
        val c = URL("https://127.0.0.1:$port$path").openConnection() as HttpsURLConnection
        c.sslSocketFactory = ctx.socketFactory
        c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
        c.connectTimeout = 5_000
        c.readTimeout = 5_000
        val code = c.responseCode
        val body = (if (code < 400) c.inputStream else c.errorStream)?.use { it.readAllBytes().decodeToString() }.orEmpty()
        return code to body
    }

    private fun caller(id: String) = pki.clientContext(pki.svid("$TD/$id"))

    @Test
    fun `ASVS 1_9_2 the service knows itself from its SVID`() {
        assertEquals(SpiffeId("facepal.local", "cell-01", "transaction-engine"), tls.self)
    }

    @Test
    fun `ASVS 1_9_2 and 1_2_2 a caller the contract names is answered`() {
        assertEquals(200, get("/internal/v1/payments", caller("ns/cell-01/sa/payment-request")).first)
    }

    @Test
    fun `ASVS 1_2_2 a caller the contract does not name is refused`() {
        val (code, body) = get("/internal/v1/payments", caller("ns/cell-01/sa/merchant-api"))
        assertEquals(403, code)
        assertTrue(body.contains("CALLER_NOT_ALLOWED"), body)
    }

    @Test
    fun `ASVS 1_2_2 the same service in another cell is refused`() {
        assertEquals(403, get("/internal/v1/payments", caller("ns/cell-02/sa/payment-request")).first)
    }

    @Test
    fun `ASVS 1_2_2 a path the contract does not list is refused even to a named service`() {
        assertEquals(403, get("/internal/v1/not-in-the-file", caller("ns/cell-01/sa/payment-request")).first)
    }

    @Test
    fun `ASVS 9_2_2 a client without a workload certificate cannot connect`() {
        assertThrows<IOException> { get("/internal/v1/payments", pki.clientContext(null)) }
    }

    @Test
    fun `ASVS 9_2_2 a certificate from another trust domain cannot connect`() {
        val other = TestPki("facepal.prod")
        assertThrows<IOException> {
            get("/internal/v1/payments", other.clientContext(other.svid("spiffe://facepal.prod/ns/cell-01/sa/payment-request")))
        }
    }

    @Test
    fun `ASVS 9_1_2 TLS 1_2 is refused`() {
        assertThrows<IOException> {
            get("/internal/v1/payments", pki.clientContext(pki.svid("$TD/ns/cell-01/sa/payment-request"), "TLSv1.2"))
        }
    }

    @Test
    fun `ASVS 9_2_2 plain HTTP on the API port gets no answer from the API`() {
        val c = URL("http://127.0.0.1:$port/internal/v1/payments").openConnection() as java.net.HttpURLConnection
        c.connectTimeout = 5_000
        c.readTimeout = 5_000
        val answered = runCatching { c.responseCode }.getOrNull()
        assertTrue(answered == null || answered == 400, "plain HTTP was answered with $answered")
    }

    @Test
    fun `the management port stays plain for probes`() {
        val c = URL("http://127.0.0.1:$managementPort/actuator/health").openConnection() as java.net.HttpURLConnection
        assertEquals(200, c.responseCode)
    }

    @Test
    fun `ASVS 1_2_2 the local test runner reaches listed paths only`() {
        val ctx = pki.clientContext(runner)
        assertEquals(200, get("/internal/v1/bank-results", ctx).first)
        assertEquals(200, get("/internal/v1/payments", ctx).first)
        assertEquals(403, get("/internal/v1/not-in-the-file", ctx).first)
    }

    @Test
    fun `ASVS 1_2_2 test callers are refused outside the local trust domain`() {
        assertThrows<IllegalArgumentException> {
            WorkloadTls(
                null,
                Callers.load(),
                SpiffeId("facepal.sandbox", "cell-01", "transaction-engine"),
                listOf(SpiffeId.parse(runner.id)!!),
            )
        }
    }

    private fun clientOf(id: String): WorkloadTls {
        val callerDir = Files.createTempDirectory("caller")
        pki.write(callerDir, pki.svid("$TD/$id"))
        val stores = PemSslStoreBundle(
            PemSslStoreDetails.forCertificate(callerDir.resolve(WorkloadFiles.CERT).toUri().toString())
                .withPrivateKey(callerDir.resolve(WorkloadFiles.KEY).toUri().toString()),
            PemSslStoreDetails.forCertificate(callerDir.resolve(WorkloadFiles.BUNDLE).toUri().toString()),
        )
        val registry = DefaultSslBundleRegistry(WorkloadFiles.BUNDLE_NAME, SslBundle.of(stores))
        return WorkloadTls(registry, Callers.load(), WorkloadTls.selfFrom(callerDir.toString()), emptyList())
    }

    @Test
    fun `ASVS 1_9_2 a client reaches the service it means to call`() {
        val client = clientOf("ns/cell-01/sa/payment-request")
        val request = client.requestFactory("transaction-engine", Duration.ofSeconds(2), Duration.ofSeconds(5))
            .createRequest(URI("https://127.0.0.1:$port/internal/v1/payments"), HttpMethod.GET)
        request.execute().use { assertEquals(200, it.statusCode.value()) }
    }

    @Test
    fun `ASVS 1_9_2 a client refuses a server that is not the service it meant to call`() {
        val client = clientOf("ns/cell-01/sa/payment-request")
        val request = client.requestFactory("trust-engine", Duration.ofSeconds(2), Duration.ofSeconds(5))
            .createRequest(URI("https://127.0.0.1:$port/internal/v1/payments"), HttpMethod.GET)
        assertThrows<IOException> { request.execute() }
    }

    @Test
    fun `ASVS 1_9_2 a client refuses plain http once it has an SVID`() {
        val client = clientOf("ns/cell-01/sa/payment-request")
        val factory = client.requestFactory("transaction-engine", Duration.ofSeconds(2), Duration.ofSeconds(5))
        assertThrows<IllegalArgumentException> {
            factory.createRequest(URI("http://127.0.0.1:$port/internal/v1/payments"), HttpMethod.GET).execute()
        }
    }

    // ADR-0054: the risk engine calls its models with java.net.http, not a RestClient.
    @Test
    fun `ASVS 1_9_2 a java HttpClient reaches the service it means to call and no other`() {
        val client = clientOf("ns/cell-01/sa/payment-request")
        val req = java.net.http.HttpRequest.newBuilder(URI("https://127.0.0.1:$port/internal/v1/payments")).GET().build()
        val http = client.httpClient("transaction-engine", Duration.ofSeconds(2))
        assertEquals(200, http().send(req, java.net.http.HttpResponse.BodyHandlers.discarding()).statusCode())
        assertTrue(http() === http(), "one client while the SVID stays the same")
        assertThrows<IOException> {
            client.httpClient("trust-engine", Duration.ofSeconds(2))().send(req, java.net.http.HttpResponse.BodyHandlers.discarding())
        }
    }

    @Test
    fun `ASVS 1_9_2 a java HttpClient caller is told to use https once it has an SVID`() {
        val client = clientOf("ns/cell-01/sa/payment-request")
        assertThrows<IllegalArgumentException> { client.requireHttps("transaction-engine", "http://127.0.0.1:$port") }
        client.requireHttps("transaction-engine", "https://127.0.0.1:$port")
        WorkloadTls(null, Callers.load(), null, emptyList()).requireHttps("transaction-engine", "http://127.0.0.1:$port")
    }

    @Test
    fun `ASVS 2_10_1 a rotated SVID is served without a restart`() {
        fun served(): X509Certificate {
            val c = URL("https://127.0.0.1:$port/internal/v1/payments").openConnection() as HttpsURLConnection
            c.sslSocketFactory = caller("ns/cell-01/sa/payment-request").socketFactory
            c.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
            c.responseCode
            return c.serverCertificates[0] as X509Certificate
        }
        val before = served().serialNumber
        pki.write(dir, pki.svid("$TD/ns/cell-01/sa/transaction-engine"))
        val deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos()
        var now = before
        while (now == before && System.nanoTime() < deadline) {
            Thread.sleep(200)
            now = served().serialNumber
        }
        assertNotEquals(before, now)
    }
}
