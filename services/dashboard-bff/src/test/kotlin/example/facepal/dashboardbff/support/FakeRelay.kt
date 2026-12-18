package example.facepal.dashboardbff.support

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** The bank's notification relay (ADR-0046): HTTPS with a certificate made for the run; it keeps what it was sent. */
class FakeRelay {
    private val dir: File = Files.createTempDirectory("relay").toFile()
    private val pass = UUID.randomUUID().toString()
    val caFile = File(dir, "ca.pem")
    val bodies = CopyOnWriteArrayList<String>()

    @Volatile var down = false
    val url: String

    init {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val store = File(dir, "relay.p12").path

        fun run(vararg args: String) {
            val p = ProcessBuilder(keytool, *args).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "keytool: $out" }
        }
        run(
            "-genkeypair", "-alias", "relay", "-keyalg", "EC", "-groupname", "secp256r1", "-dname", "CN=relay.test",
            "-ext", "SAN=ip:127.0.0.1", "-validity", "2", "-storetype", "PKCS12", "-keystore", store, "-storepass", pass,
        )
        run("-exportcert", "-rfc", "-alias", "relay", "-keystore", store, "-storepass", pass, "-file", caFile.path)
        val ks = KeyStore.getInstance("PKCS12").apply { File(store).inputStream().use { load(it, pass.toCharArray()) } }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pass.toCharArray()) }
        val ctx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        val server = HttpsServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(ctx)
        server.createContext("/messages") { ex ->
            val body = ex.requestBody.readAllBytes().decodeToString()
            val status =
                when {
                    down -> 503
                    ex.requestMethod != "POST" || ex.requestHeaders.getFirst("Content-Type") != "application/json" -> 400
                    else -> 202.also { bodies += body }
                }
            ex.sendResponseHeaders(status, -1)
            ex.close()
        }
        server.start()
        url = "https://127.0.0.1:${server.address.port}/messages"
    }
}
