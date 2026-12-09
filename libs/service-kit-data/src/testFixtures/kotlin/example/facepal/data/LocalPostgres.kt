package example.facepal.data

import org.junit.jupiter.api.Assumptions
import org.springframework.test.context.DynamicPropertyRegistry
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.TimeUnit

/**
 * A real PostgreSQL for tests, started once per JVM from the binaries installed on the machine
 * (Ubuntu's postgresql package, Homebrew, or PG_BIN). No Docker needed. Each caller gets its own
 * database. When no binaries are found the test is skipped, unless FACEPAL_REQUIRE_POSTGRES=1
 * (set in CI), which turns the skip into a failure.
 *
 * Trust authentication on 127.0.0.1 and a random port: test data only, deleted at exit.
 */
object LocalPostgres {
    private const val USER = "facepal"
    private val server: Server? by lazy { start() }

    private class Server(val port: Int, val bin: File)

    /** Registers spring.datasource.* for a fresh database named after [name]. */
    fun register(registry: DynamicPropertyRegistry, name: String) {
        val url = jdbcUrl(name)
        registry.add("spring.datasource.url") { url }
        registry.add("spring.datasource.username") { USER }
        registry.add("spring.datasource.password") { "" }
    }

    /** Creates database [name] (dropping an old one) and returns its JDBC URL. */
    @Synchronized
    fun jdbcUrl(name: String): String {
        val srv = server ?: unavailable()
        require(Regex("^[a-z][a-z0-9_]{0,40}$").matches(name)) { "database name: $name" }
        DriverManager.getConnection("jdbc:postgresql://127.0.0.1:${srv.port}/postgres", USER, "").use { c ->
            c.createStatement().use {
                it.execute("DROP DATABASE IF EXISTS $name WITH (FORCE)")
                it.execute("CREATE DATABASE $name")
            }
        }
        return "jdbc:postgresql://127.0.0.1:${srv.port}/$name"
    }

    /**
     * Returns a plain-SQL export of database [name] (schema and data), as an operator's backup would
     * hold it. Used by tests that prove no plaintext secret or reference reaches the database.
     */
    fun dump(name: String): String {
        val srv = server ?: unavailable()
        require(Regex("^[a-z][a-z0-9_]{0,40}$").matches(name)) { "database name: $name" }
        val p =
            ProcessBuilder(
                "${srv.bin.path}/pg_dump", "-h", "127.0.0.1", "-p", "${srv.port}", "-U", USER,
                "--no-owner", "--inserts", name,
            ).start()
        val out = p.inputStream.bufferedReader().readText()
        val err = p.errorStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "pg_dump failed: $err" }
        return out
    }

    private fun unavailable(): Nothing {
        val msg = "PostgreSQL binaries not found (install postgresql or set PG_BIN)"
        if (System.getenv("FACEPAL_REQUIRE_POSTGRES") == "1") error(msg)
        Assumptions.abort<Nothing>(msg)
        error(msg)
    }

    private fun binDir(): File? {
        System.getenv("PG_BIN")?.let { return File(it).takeIf { d -> File(d, "pg_ctl").canExecute() } }
        val candidates =
            (File("/usr/lib/postgresql").listFiles()?.map { File(it, "bin") } ?: emptyList()) +
                listOf(File("/opt/homebrew/bin"), File("/usr/local/bin"), File("/usr/bin"))
        return candidates
            .filter { File(it, "pg_ctl").canExecute() && File(it, "initdb").canExecute() }
            .maxByOrNull { it.path }
    }

    private fun start(): Server? {
        val bin = binDir() ?: return null
        val root = System.getProperty("user.name") == "root"
        val dir = Files.createTempDirectory("facepal-pg").toFile()
        val data = File(dir, "data")
        val port = ServerSocket(0).use { it.localPort }
        // PostgreSQL refuses to run as root; in root containers run it as nobody.
        val asUser = if (root) listOf("runuser", "-u", "nobody", "--") else emptyList()
        if (root) run(listOf("chmod", "777", dir.path))
        run(asUser + listOf("${bin.path}/initdb", "-D", data.path, "-U", USER, "--auth=trust", "-E", "UTF8", "--no-sync"))
        run(
            asUser +
                listOf(
                    "${bin.path}/pg_ctl", "-D", data.path, "-w", "-l", File(dir, "log").path, "start",
                    "-o", "-p $port -k ${dir.path} -c listen_addresses=127.0.0.1 -c fsync=off -c max_connections=200",
                ),
        )
        Runtime.getRuntime().addShutdownHook(
            Thread {
                runCatching { run(asUser + listOf("${bin.path}/pg_ctl", "-D", data.path, "-m", "immediate", "stop")) }
                dir.deleteRecursively()
            },
        )
        return Server(port, bin)
    }

    private fun run(cmd: List<String>) {
        val p = ProcessBuilder(cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "${cmd.joinToString(" ")} failed: $out" }
    }
}
