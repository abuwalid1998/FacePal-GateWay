package example.facepal.crypto

import java.io.File
import java.net.http.HttpClient
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.time.Duration
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

/**
 * The client that carries a service's Vault token. With [caFile] (VAULT_CACERT, the platform's CA
 * for Vault, ADR-0090) it trusts that CA alone, not the machine's; a file that is named but
 * missing stops the service from starting.
 */
fun vaultHttpClient(caFile: String = System.getenv("VAULT_CACERT").orEmpty()): HttpClient {
    val builder = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500))
    if (caFile.isNotBlank()) builder.sslContext(trusting(File(caFile)))
    return builder.build()
}

private fun trusting(ca: File): SSLContext {
    val certificates = ca.inputStream().use { CertificateFactory.getInstance("X.509").generateCertificates(it) }
    require(certificates.isNotEmpty()) { "no certificate in the Vault CA file" }
    val store = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
    certificates.forEachIndexed { i, c -> store.setCertificateEntry("vault-ca-$i", c) }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(store) }
    return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
}
