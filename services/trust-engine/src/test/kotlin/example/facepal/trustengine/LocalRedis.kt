package example.facepal.trustengine

import org.junit.jupiter.api.Assumptions
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit

/**
 * A real Redis for tests, started once per JVM from the installed redis-server on a random port,
 * in memory only. Skipped when the binary is missing, unless FACEPAL_REQUIRE_REDIS=1 (CI).
 */
object LocalRedis {
    val port: Int by lazy { start() }

    private fun start(): Int {
        val bin = listOf("/usr/bin/redis-server", "/usr/local/bin/redis-server", "/opt/homebrew/bin/redis-server").firstOrNull {
            File(it).canExecute()
        }
        if (bin == null) {
            check(System.getenv("FACEPAL_REQUIRE_REDIS") != "1") { "redis-server not found and FACEPAL_REQUIRE_REDIS=1" }
            Assumptions.abort<Unit>("redis-server not installed")
        }
        val port = ServerSocket(0).use { it.localPort }
        val proc = ProcessBuilder(bin, "--port", "$port", "--bind", "127.0.0.1", "--save", "", "--appendonly", "no").redirectErrorStream(
            true,
        ).start()
        Runtime.getRuntime().addShutdownHook(Thread { proc.destroy() })
        repeat(100) {
            try {
                Socket("127.0.0.1", port).close()
                return port
            } catch (e: Exception) {
                TimeUnit.MILLISECONDS.sleep(50)
            }
        }
        error("redis-server did not start")
    }
}
