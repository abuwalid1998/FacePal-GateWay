package example.facepal.crypto

import org.junit.jupiter.api.Assumptions
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * A real Vault for tests: `vault server -dev` in memory on a random port, with a root token
 * generated now and written to a 0600 file and Transit enabled. [transitKey] creates a key as
 * platform/security/vault/configure.sh does (derived, not exportable). The binary comes from
 * VAULT_BIN or PATH. Skipped when missing, unless FACEPAL_REQUIRE_VAULT=1 (CI).
 */
object LocalVault {
    class Server(val address: String, val tokenFile: String, private val token: String, val caFile: String = "") {
        fun post(path: String, json: String): HttpResponse<String> = vaultHttpClient(caFile).send(
            HttpRequest.newBuilder(URI.create("$address$path"))
                .header("X-Vault-Token", token)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
    }

    val server: Server by lazy { start() }

    /** The same over TLS, with a certificate from a CA the dev server makes for itself. */
    val tls: Server by lazy { start(tls = true) }

    /** Starts the server if needed and makes sure the derived key [name] exists. */
    @Synchronized
    fun transitKey(name: String): Server {
        val s = server
        val key = s.post("/v1/transit/keys/$name", """{"derived":true,"exportable":false}""")
        check(key.statusCode() in 200..299) { "creating the transit key failed: ${key.statusCode()}" }
        return s
    }

    private fun binary(): String? {
        System.getenv("VAULT_BIN")?.let { if (File(it).canExecute()) return it }
        val path = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "vault") }
        return (path + listOf(File("/usr/bin/vault"), File("/usr/local/bin/vault"), File("/opt/homebrew/bin/vault")))
            .firstOrNull { it.canExecute() }
            ?.path
    }

    private fun start(tls: Boolean = false): Server {
        val bin = binary()
        if (bin == null) {
            check(System.getenv("FACEPAL_REQUIRE_VAULT") != "1") { "vault not found and FACEPAL_REQUIRE_VAULT=1" }
            Assumptions.abort<Unit>("vault binary not installed (set VAULT_BIN)")
        }
        val dir = Files.createTempDirectory("facepal-vault").toFile()
        val token = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val tokenFile = File(dir, "token")
        Files.createFile(tokenFile.toPath(), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
        tokenFile.writeText(token)
        val port = ServerSocket(0).use { it.localPort }
        val pb =
            ProcessBuilder(
                listOf(bin, "server", "-dev", "-dev-root-token-id=$token", "-dev-listen-address=127.0.0.1:$port") +
                    if (tls) listOf("-dev-tls", "-dev-tls-cert-dir=$dir") else emptyList(),
            )
                .redirectErrorStream(true)
                .redirectOutput(File(dir, "log"))
        pb.environment()["HOME"] = dir.path // the dev server writes ~/.vault-token
        pb.environment().remove("VAULT_TOKEN")
        val proc = pb.start()
        Runtime.getRuntime().addShutdownHook(
            Thread {
                proc.destroy()
                dir.deleteRecursively()
            },
        )
        val server = if (tls) {
            Server("https://127.0.0.1:$port", tokenFile.path, token, File(dir, "vault-ca.pem").path)
        } else {
            Server("http://127.0.0.1:$port", tokenFile.path, token)
        }
        repeat(100) {
            val up = runCatching { server.post("/v1/sys/mounts/transit", """{"type":"transit"}""").statusCode() }.getOrNull()
            if (up != null && up in 200..299) return server
            TimeUnit.MILLISECONDS.sleep(100)
        }
        error("vault dev server did not start: ${File(dir, "log").readText()}")
    }
}
