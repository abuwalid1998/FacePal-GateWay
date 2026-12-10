package example.facepal.fpidvault.crypto

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.cert.CertificateFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.Base64

/** Trust anchors are public certificates, kept as files so a rotation is a reviewed change. */
object TrustAnchors {
    /** Google's list format (https://android.googleapis.com/attestation/root): a JSON array of PEM certificates. */
    fun googleRoots(json: String, mapper: ObjectMapper = ObjectMapper()): List<PublicKey> =
        mapper.readTree(json).map { pem(it.asText()) }.also { require(it.isNotEmpty()) { "no Google attestation roots" } }

    fun pem(text: String): PublicKey = CertificateFactory.getInstance("X.509").generateCertificate(text.byteInputStream()).publicKey

    fun classpath(name: String): String =
        TrustAnchors::class.java.getResourceAsStream(name)?.use { String(it.readBytes()) } ?: error("missing resource $name")
}

/**
 * Google's attestation status list, fetched and cached. A stale list is tolerated for a day (the
 * list changes rarely); past that the check fails closed with ATTESTATION_UNAVAILABLE rather than
 * trusting a certificate that may have been revoked since.
 */
class HttpStatusList(
    private val url: String,
    private val clock: Clock,
    private val refresh: Duration = Duration.ofHours(1),
    private val maxStale: Duration = Duration.ofHours(24),
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build(),
    private val mapper: ObjectMapper = ObjectMapper(),
) : RevocationList {
    @Volatile private var entries: Set<String> = emptySet()

    @Volatile private var fetchedAt: Instant? = null

    override fun isRevoked(serialHex: String): Boolean {
        current()
        return serialHex.lowercase().trimStart('0') in entries
    }

    @Synchronized
    private fun current() {
        val now = clock.instant()
        val last = fetchedAt
        if (last != null && now.isBefore(last.plus(refresh))) return
        try {
            val res = http.send(
                HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
            check(res.statusCode() == 200) { "status list answered ${res.statusCode()}" }
            entries = parse(res.body(), mapper)
            fetchedAt = now
        } catch (e: Exception) {
            if (last == null || now.isAfter(last.plus(maxStale))) {
                refuse("the attestation status list cannot be reached; try again later", "ATTESTATION_UNAVAILABLE")
            }
        }
    }

    companion object {
        fun parse(json: String, mapper: ObjectMapper = ObjectMapper()): Set<String> =
            mapper.readTree(json).path("entries").fieldNames().asSequence().map { it.lowercase().trimStart('0') }.toSet()
    }
}

/**
 * Play Integrity response keys per bank, rendered by the Vault agent as
 * `<dir>/<tenant>.json` = `{"decryption_key": <base64 AES-256>, "verification_key": <base64 DER SPKI>}`.
 * Read on use so a rotation needs no restart.
 */
class FileIntegrityKeys(private val dir: String, private val mapper: ObjectMapper = ObjectMapper()) : IntegrityKeys {
    override fun forTenant(tenantId: String): PlayIntegrity.Keys? {
        val f = File(dir, "$tenantId.json").takeIf { it.isFile } ?: return null
        return try {
            val n = mapper.readTree(f)
            val aes = Base64.getDecoder().decode(n.path("decryption_key").asText())
            require(aes.size == 32) { "decryption key must be AES-256" }
            val pub = KeyFactory.getInstance("EC").generatePublic(
                X509EncodedKeySpec(Base64.getDecoder().decode(n.path("verification_key").asText())),
            ) as ECPublicKey
            PlayIntegrity.Keys(aes, pub)
        } catch (e: Exception) {
            null
        }
    }
}
