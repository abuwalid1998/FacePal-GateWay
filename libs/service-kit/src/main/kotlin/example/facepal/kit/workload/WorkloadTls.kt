package example.facepal.kit.workload

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.ProblemHandler
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.SslBundles
import org.springframework.boot.ssl.pem.PemContent
import org.springframework.boot.web.context.WebServerInitializedEvent
import org.springframework.context.ApplicationListener
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.http.HttpStatus
import org.springframework.http.client.ClientHttpRequestFactory
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.UriUtils
import java.net.HttpURLConnection
import java.net.Socket
import java.net.http.HttpClient
import java.nio.file.Path
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/** The SVID files spiffe-helper writes (ADR-0052). */
object WorkloadFiles {
    const val CERT = "svid.pem"
    const val KEY = "svid_key.pem"
    const val BUNDLE = "bundle.pem"
    const val BUNDLE_NAME = "facepal-workload"

    /** The only trust domain where WORKLOAD_TEST_CALLERS may be set: the local stack's. */
    const val LOCAL_TRUST_DOMAIN = "facepal.local"

    fun dir(env: org.springframework.core.env.Environment): String? =
        (env.getProperty("facepal.workload.tls-dir") ?: env.getProperty("WORKLOAD_TLS_DIR"))?.takeIf { it.isNotBlank() }

    fun testCallers(env: org.springframework.core.env.Environment): String? =
        env.getProperty("facepal.workload.test-callers") ?: env.getProperty("WORKLOAD_TEST_CALLERS")
}

/**
 * With `facepal.workload.tls-dir` (WORKLOAD_TLS_DIR) set, the API port serves TLS 1.3 only and
 * needs a client certificate from the trust bundle; the files are watched and reloaded as SPIRE
 * rotates them. The management port (probes, metrics) stays plain.
 */
class WorkloadTlsEnvironment : EnvironmentPostProcessor {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        environment.propertySources.addFirst(WorkloadTlsProperties(environment))
    }
}

/**
 * Read when asked, not when added, so a directory set after environment post-processing (a test's
 * dynamic property) is seen too. It never answers for `facepal.workload.tls-dir` itself.
 */
private class WorkloadTlsProperties(private val env: ConfigurableEnvironment) :
    // The source object is not the environment: Spring Boot would walk into it as nested sources.
    EnumerablePropertySource<Any>("facepalWorkloadTls", Any()) {
    private val reading = ThreadLocal.withInitial { false }

    private fun props(): Map<String, String> {
        // Reading the directory goes back through the environment, and so through this source.
        if (reading.get()) return emptyMap()
        reading.set(true)
        val dir = try {
            WorkloadFiles.dir(env)
        } finally {
            reading.set(false)
        } ?: return emptyMap()
        val p = "spring.ssl.bundle.pem.${WorkloadFiles.BUNDLE_NAME}"
        return mapOf(
            "$p.keystore.certificate" to "file:${Path.of(dir, WorkloadFiles.CERT)}",
            "$p.keystore.private-key" to "file:${Path.of(dir, WorkloadFiles.KEY)}",
            "$p.truststore.certificate" to "file:${Path.of(dir, WorkloadFiles.BUNDLE)}",
            "$p.reload-on-update" to "true",
            "$p.options.enabled-protocols" to "TLSv1.3",
            "server.ssl.bundle" to WorkloadFiles.BUNDLE_NAME,
            "server.ssl.client-auth" to "need",
            "management.server.ssl.enabled" to "false",
        )
    }

    override fun getPropertyNames(): Array<String> = props().keys.toTypedArray()

    override fun getProperty(name: String): Any? =
        if (name.startsWith("spring.ssl.bundle.pem.") || name.startsWith("server.ssl.") || name == "management.server.ssl.enabled") {
            props()[name]
        } else {
            null
        }
}

/**
 * This workload's identity and its mutual TLS clients. Without WORKLOAD_TLS_DIR it hands out plain
 * HTTP clients, as services did before ADR-0052, and [self] is null.
 */
class WorkloadTls(private val bundles: SslBundles?, val callers: Callers, val self: SpiffeId?, testCallers: List<SpiffeId>) {
    val testCallers: Set<SpiffeId> = testCallers.toSet()
    private val contexts = ConcurrentHashMap<SpiffeId, SSLContext>()

    init {
        require(this.testCallers.isEmpty() || self?.trustDomain == WorkloadFiles.LOCAL_TRUST_DOMAIN) {
            "WORKLOAD_TEST_CALLERS is for trust domain ${WorkloadFiles.LOCAL_TRUST_DOMAIN} only (ADR-0052)"
        }
        bundles?.addBundleUpdateHandler(WorkloadFiles.BUNDLE_NAME) { contexts.clear() }
    }

    val enabled get() = self != null

    /** The SPIFFE ID [service] has, as seen from this workload (its cell, or pci). */
    fun idOf(service: String): SpiffeId {
        val me = checkNotNull(self) { "workload TLS is off" }
        val ns = when (callers.zone(service) ?: error("$service is not in contracts/callers.yaml")) {
            "cell" -> me.namespace.also { check(Callers.CELL.matches(it)) { "only a cell workload calls $service in its own cell" } }
            else -> callers.zone(service)!!
        }
        return SpiffeId(me.trustDomain, ns, service)
    }

    /**
     * A request factory for calls to [service]. With workload TLS it presents this workload's SVID
     * and accepts only a server whose SVID is [service]'s; the URL must then be https.
     */
    fun requestFactory(service: String, connect: Duration, read: Duration): ClientHttpRequestFactory {
        if (!enabled) {
            return SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(connect)
                setReadTimeout(read)
            }
        }
        val expected = idOf(service)
        return object : SimpleClientHttpRequestFactory() {
            override fun prepareConnection(connection: HttpURLConnection, httpMethod: String) {
                require(connection is HttpsURLConnection) { "calls to $service need an https URL with workload TLS (ADR-0052)" }
                connection.sslSocketFactory = context(expected).socketFactory
                // The trust manager has checked the server's SPIFFE ID; SVIDs carry no host names.
                connection.hostnameVerifier = javax.net.ssl.HostnameVerifier { _, _ -> true }
                super.prepareConnection(connection, httpMethod)
            }
        }.apply {
            setConnectTimeout(connect)
            setReadTimeout(read)
        }
    }

    /**
     * A java.net.http client for calls to [service], for code that does not use a RestClient. With
     * workload TLS it presents this workload's SVID and accepts only [service]'s SVID; the supplier
     * builds a new client once the SVID or bundle rotates. Without it, a plain client.
     */
    fun httpClient(service: String, connect: Duration): () -> HttpClient {
        fun build(ctx: SSLContext?) = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(connect)
            .apply { if (ctx != null) sslContext(ctx) }.build()
        if (!enabled) {
            val plain = build(null)
            return { plain }
        }
        val expected = idOf(service)
        val current = AtomicReference<Pair<SSLContext, HttpClient>?>(null)
        return {
            val ctx = context(expected)
            current.get()?.takeIf { it.first === ctx }?.second ?: build(ctx).also { current.set(ctx to it) }
        }
    }

    /** With workload TLS a URL for [service] must be https (ADR-0052). */
    fun requireHttps(service: String, url: String) {
        require(!enabled || url.startsWith("https://")) { "calls to $service need an https URL with workload TLS (ADR-0052)" }
    }

    /** An SSL context that presents this workload's SVID and accepts only [expected] as the server. */
    fun context(expected: SpiffeId): SSLContext = contexts.computeIfAbsent(expected) {
        val bundle: SslBundle = checkNotNull(bundles).getBundle(WorkloadFiles.BUNDLE_NAME)
        val managers = bundle.managers
        val trust = managers.trustManagers.filterIsInstance<X509TrustManager>().single()
        SSLContext.getInstance("TLSv1.3").apply { init(managers.keyManagers, arrayOf(ServerIdTrustManager(trust, expected)), null) }
    }

    /** Checks the chain against the bundle, then that the server is the workload we meant to call. */
    private class ServerIdTrustManager(private val inner: X509TrustManager, private val expected: SpiffeId) : X509ExtendedTrustManager() {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            inner.checkServerTrusted(chain, authType)
            val id = SpiffeId.of(chain[0])
            if (id != expected) throw CertificateException("server is $id, expected $expected")
        }

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
            checkServerTrusted(chain, authType)

        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
            checkServerTrusted(chain, authType)

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = throw CertificateException("client side only")

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, socket: Socket?) =
            throw CertificateException("client side only")

        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String, engine: SSLEngine?) =
            throw CertificateException("client side only")

        override fun getAcceptedIssuers(): Array<X509Certificate> = inner.acceptedIssuers
    }

    companion object {
        fun selfFrom(dir: String): SpiffeId {
            val cert = PemContent.load(Path.of(dir, WorkloadFiles.CERT)).certificates.first()
            return SpiffeId.of(cert) ?: error("${WorkloadFiles.CERT} carries no SPIFFE ID")
        }

        fun parseTestCallers(value: String?): List<SpiffeId> = value.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }
            .map { SpiffeId.parse(it) ?: error("WORKLOAD_TEST_CALLERS: not a SPIFFE ID: $it") }
    }
}

/**
 * Answers a request on the API port only when contracts/callers.yaml names the caller's SPIFFE ID
 * for the path (ADR-0052). Requests on the management port are left alone.
 */
class CallerFilter(private val tls: WorkloadTls, private val mapper: ObjectMapper) :
    OncePerRequestFilter(),
    ApplicationListener<WebServerInitializedEvent> {
    @Volatile
    private var apiPort = 0

    override fun onApplicationEvent(event: WebServerInitializedEvent) {
        if (event.applicationContext.serverNamespace == null) apiPort = event.webServer.port
    }

    override fun shouldNotFilter(request: HttpServletRequest) = !tls.enabled || (apiPort != 0 && request.localPort != apiPort)

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val self = tls.self!!
        val chainCerts = request.getAttribute("jakarta.servlet.request.X509Certificate") as? Array<*>
        val caller = (chainCerts?.firstOrNull() as? X509Certificate)?.let { SpiffeId.of(it) }
        val path = UriUtils.decode(request.requestURI.removePrefix(request.contextPath), Charsets.UTF_8)
        when {
            caller == null -> refuse(
                response,
                HttpStatus.UNAUTHORIZED,
                "CALLER_NOT_IDENTIFIED",
                "a workload certificate with a SPIFFE ID is needed",
            )
            !normal(path) -> refuse(response, HttpStatus.BAD_REQUEST, "INVALID_PATH", "the path is not in normal form")
            tls.callers.allows(self, path, caller) -> chain.doFilter(request, response)
            caller in tls.testCallers && tls.callers.listed(self, path) -> chain.doFilter(request, response)
            else -> {
                logger.warn("refused caller $caller for ${request.method} $path")
                refuse(response, HttpStatus.FORBIDDEN, "CALLER_NOT_ALLOWED", "this workload may not call this path")
            }
        }
    }

    private fun normal(path: String) = path.startsWith("/") &&
        !path.contains("//") &&
        ";" !in path &&
        path.split("/").none { it == "." || it == ".." }

    private fun refuse(response: HttpServletResponse, status: HttpStatus, code: String, detail: String) {
        response.status = status.value()
        response.contentType = "application/problem+json"
        mapper.writeValue(response.outputStream, ProblemHandler.problem(status, code, detail).body)
    }
}
