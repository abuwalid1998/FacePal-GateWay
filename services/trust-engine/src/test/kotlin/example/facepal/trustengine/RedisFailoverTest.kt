package example.facepal.trustengine

import example.facepal.trustengine.replay.RedisReplayStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.data.redis.core.StringRedisTemplate
import java.io.File
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration

/** ADR-0089: a cell finds the Redis that takes writes through Sentinel, with the settings its deploy values give. */
class RedisFailoverTest {
    @TempDir
    lateinit var dir: Path
    private val started = mutableListOf<Process>()

    @AfterEach
    fun stop() = started.forEach { it.destroyForcibly() }

    @Test
    fun `B1 a used nonce is still known after the Redis that took it is lost`() {
        LocalRedis.port // skips without Redis, or fails where it is required
        val (first, second, sentinel) = List(3) { ServerSocket(0) }.onEach { it.close() }.map { it.localPort }
        val master = redis(first, "")
        redis(second, "replicaof 127.0.0.1 $first")
        redis(
            sentinel,
            "sentinel monitor myMaster 127.0.0.1 $first 1\nsentinel down-after-milliseconds myMaster 500\nsentinel failover-timeout myMaster 2000",
            "--sentinel",
        )
        ApplicationContextRunner().withConfiguration(AutoConfigurations.of(RedisAutoConfiguration::class.java)).withPropertyValues(
            "spring.data.redis.host=nobody.invalid",
            "spring.data.redis.sentinel.master=myMaster",
            "spring.data.redis.sentinel.nodes=127.0.0.1:$sentinel",
            "spring.data.redis.timeout=1s",
        ).run { context ->
            val store = RedisReplayStore(context.getBean(StringRedisTemplate::class.java))
            val ttl = Duration.ofMinutes(10)
            until { store.claim("n1", "first", ttl) in setOf(null, "first") }
            until { cli(second, "dbsize") == "1" && cli(sentinel, "sentinel", "replicas", "myMaster").contains("$second") }

            master.destroyForcibly().waitFor()

            until { store.claim("n2", "other", ttl) in setOf(null, "other") }
            assertEquals("first", store.holder("n1"))
        }
    }

    private fun redis(port: Int, config: String, vararg mode: String): Process {
        val file = dir.resolve("$port.conf").toFile()
        file.writeText("port $port\nbind 127.0.0.1\ndir $dir\n" + (if (mode.isEmpty()) "save \"\"\n" else "") + config + "\n")
        val bin = BINS.first { File(it).canExecute() }
        return ProcessBuilder(bin, file.path, *mode).redirectErrorStream(true).redirectOutput(File("$file.log")).start().also {
            started +=
                it
        }
    }

    private fun cli(port: Int, vararg command: String): String {
        val p = ProcessBuilder("redis-cli", "-p", "$port", *command).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().trim()
    }

    private fun until(done: () -> Boolean) {
        val end = System.nanoTime() + Duration.ofSeconds(30).toNanos()
        while (!runCatching(done).getOrDefault(false)) {
            check(System.nanoTime() < end) { "not within 30 s" }
            Thread.sleep(100)
        }
    }

    private companion object {
        val BINS = listOf("/usr/bin/redis-server", "/usr/local/bin/redis-server", "/opt/homebrew/bin/redis-server")
    }
}
