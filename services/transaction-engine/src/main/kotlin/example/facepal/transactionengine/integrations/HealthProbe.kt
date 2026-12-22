package example.facepal.transactionengine.integrations

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.Duration
import java.time.Instant
import javax.net.ssl.SSLSession

/**
 * One heartbeat: did the health check answer 2xx, how long it took, and when the first certificate
 * of the connection expires (null when there was no TLS connection).
 */
data class Probe(val ok: Boolean, val latencyMs: Long, val certificateExpiresAt: Instant? = null)

/** The banks whose connector has a health check, and the check itself (ADR-0029 2b). */
interface HealthProbe {
    fun tenants(): Set<String>

    fun check(tenantId: String): Probe
}

/**
 * GETs each bank's connector `/healthz` (connector-v1 `getHealth`). Only the status code, the
 * time and the certificates' end (IN-07) are kept; the body is discarded. In connector mode [http] is the same mutual-TLS
 * client the instructions use.
 */
class HttpHealthProbe(
    private val urls: Map<String, URI>,
    private val http: HttpClient,
    private val timeout: Duration = Duration.ofSeconds(2),
    private val nanos: () -> Long = System::nanoTime,
    /** When the engine's own client certificate expires; read at each check, so a renewed file counts. */
    private val clientCertificateExpiry: () -> Instant? = { null },
) : HealthProbe {
    override fun tenants(): Set<String> = urls.keys

    override fun check(tenantId: String): Probe {
        val url = urls[tenantId] ?: return Probe(false, 0)
        val start = nanos()
        var expires: Instant? = null
        val ok =
            try {
                val request = HttpRequest.newBuilder(url).timeout(timeout).GET().build()
                val response = http.send(request, HttpResponse.BodyHandlers.discarding())
                expires = response.sslSession().map { serverExpiry(it) }.orElse(null)
                response.statusCode() in 200..299
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            } catch (e: Exception) {
                false
            }
        return Probe(ok, (nanos() - start) / 1_000_000, listOfNotNull(expires, clientCertificateExpiry()).minOrNull())
    }

    companion object {
        private fun serverExpiry(session: SSLSession): Instant? =
            session.peerCertificates.filterIsInstance<X509Certificate>().minOfOrNull { it.notAfter.toInstant() }

        /** The earliest end in a PEM file of certificates; null when it cannot be read. */
        fun pemExpiry(file: Path): Instant? = runCatching {
            Files.newInputStream(file).use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
                .filterIsInstance<X509Certificate>().minOfOrNull { it.notAfter.toInstant() }
        }.getOrNull()

        /** Every bank's ID from the tenant files. */
        fun tenantIds(tenantsDir: String): Set<String> {
            val yaml = YAMLMapper()
            return (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                .mapNotNull { f -> yaml.readTree(f).path("id").takeIf { it.isTextual }?.asText() }
                .toSet()
        }

        /**
         * `connector.health_url` from each tenant file, overridden per bank by [overrides]
         * (CONNECTOR_HEALTH_URLS="sbka=https://...,sbkb=https://..."). Only https: the check
         * travels through the bank's mTLS ingress like the instructions.
         */
        fun connectorUrls(tenantsDir: String, overrides: String): Map<String, URI> {
            val yaml = YAMLMapper()
            val fromFiles =
                (File(tenantsDir).listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                    .mapNotNull { f ->
                        val t = yaml.readTree(f)
                        t.path("connector").path("health_url").takeIf { it.isTextual }?.let { t.path("id").asText() to it.asText() }
                    }.toMap()
            val fromEnv =
                overrides
                    .split(',')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .associate { e ->
                        val (id, url) = e.split('=', limit = 2).also { require(it.size == 2) { "CONNECTOR_HEALTH_URLS: bank=url pairs" } }
                        id.trim() to url.trim()
                    }
            return (fromFiles + fromEnv).mapValues { (id, url) ->
                URI(url).also { require(it.scheme == "https") { "the connector health check for $id must be https" } }
            }
        }
    }
}
