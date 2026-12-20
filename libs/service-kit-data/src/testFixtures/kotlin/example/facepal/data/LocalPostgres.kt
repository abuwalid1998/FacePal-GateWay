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
 * (Ubuntu's postgresql package, Homebrew, the Windows installer, or PG_BIN). No Docker needed. Each caller gets its own
 * database. When no binaries are found the test is skipped, unless FACEPAL_REQUIRE_POSTGRES=1
 * (set in CI), which turns the skip into a failure.
 *
 * Trust authentication on 127.0.0.1 and a random port: test data only, deleted at exit.
 */
object LocalPostgres {
    private const val USER = "facepal"
    private val server: Server? by lazy { start() }

    private class Server(val port: Int, val bin: File)

    private val windows = System.getProperty("os.name").startsWith("Windows")

    /** A PostgreSQL program in [bin]: pg_ctl.exe on Windows (ADR-0064), pg_ctl elsewhere. */
    private fun program(bin: File, name: String): String = File(bin, if (windows) "$name.exe" else name).path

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
                program(srv.bin, "pg_dump"), "-h", "127.0.0.1", "-p", "${srv.port}", "-U", USER,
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
        fun usable(d: File) = File(program(d, "pg_ctl")).canExecute() && File(program(d, "initdb")).canExecute()
        System.getenv("PG_BIN")?.let { return File(it).takeIf { d -> usable(d) } }
        if (windows) {
            // The EDB installer: C:\Program Files\PostgreSQL\<major>\bin; the newest major wins.
            val base = File(System.getenv("ProgramFiles") ?: "C:\\Program Files", "PostgreSQL")
            return (base.listFiles() ?: emptyArray())
                .map { File(it, "bin") }
                .filter { usable(it) }
                .maxByOrNull { it.parentFile.name.substringBefore('.').toIntOrNull() ?: -1 }
        }
        val candidates =
            (File("/usr/lib/postgresql").listFiles()?.map { File(it, "bin") } ?: emptyList()) +
                listOf(File("/opt/homebrew/bin"), File("/usr/local/bin"), File("/usr/bin"))
        return candidates
            .filter { usable(it) }
            .maxByOrNull { it.path }
    }

    private fun start(): Server? {
        val bin = binDir() ?: return null
        val root = !windows && System.getProperty("user.name") == "root"
        val dir = Files.createTempDirectory("facepal-pg").toFile()
        val data = File(dir, "data")
        val port = ServerSocket(0).use { it.localPort }
        // PostgreSQL refuses to run as root; in root containers run it as nobody.
        val asUser = if (root) listOf("runuser", "-u", "nobody", "--") else emptyList()
        if (root) run(listOf("chmod", "777", dir.path))
        run(asUser + listOf(program(bin, "initdb"), "-D", data.path, "-U", USER, "--auth=trust", "-E", "UTF8", "--no-sync"))
        // The socket goes in the test's own folder; Windows uses TCP only (its temp path may hold spaces).
        val socket = if (windows) "" else " -k ${dir.path}"
        run(
            asUser +
                listOf(
                    program(bin, "pg_ctl"), "-D", data.path, "-w", "-l", File(dir, "log").path, "start",
                    "-o", "-p $port$socket -c listen_addresses=127.0.0.1 -c fsync=off -c max_connections=200",
                ),
        )
        Runtime.getRuntime().addShutdownHook(
            Thread {
                runCatching { run(asUser + listOf(program(bin, "pg_ctl"), "-D", data.path, "-m", "immediate", "stop")) }
                dir.deleteRecursively()
            },
        )
        return Server(port, bin)
    }

    /*
     * Output goes to a file, not a pipe: on Windows the postgres server that `pg_ctl start`
     * leaves running inherits pg_ctl's output handles, so reading a pipe to its end never ends
     * (ADR-0064).
     */
    private fun run(cmd: List<String>) {
        val log = File.createTempFile("facepal-pg-", ".out")
        try {
            val p = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).start()
            val done = p.waitFor(60, TimeUnit.SECONDS)
            if (!done) p.destroyForcibly()
            check(done && p.exitValue() == 0) { "${cmd.joinToString(" ")} failed: ${log.readText()}" }
        } finally {
            log.delete()
        }
    }
}
