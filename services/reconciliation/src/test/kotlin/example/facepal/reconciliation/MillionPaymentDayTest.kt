package example.facepal.reconciliation

import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

/** The engine for a day too big to hold: FacePal's export streams from a file; outcomes are counted. */
class StreamingEngine : Engine {
    @Volatile var export: Path? = null
    val finalised = AtomicLong()
    val calls = AtomicLong()
    val exceptions: MutableMap<String, String> = java.util.concurrent.ConcurrentHashMap()

    override fun records(tenant: String, from: Instant, to: Instant, rail: String, read: (InputStream) -> Unit) {
        Files.newInputStream(export!!).buffered(1 shl 16).use(read)
    }

    override fun apply(tenant: String, outcomes: Outcomes, idempotencyKey: String): Applied {
        calls.incrementAndGet()
        finalised.addAndGet(outcomes.final.size.toLong())
        val ex = outcomes.breaks.associate { it.paymentId to exceptions.computeIfAbsent(it.paymentId) { id -> "ex_$id" } }
        return Applied(outcomes.final, emptyList(), emptyList(), ex)
    }
}

/**
 * V.6 and stage V's "done when": a simulated day of a million payments for one bank reconciles
 * with every seeded break found, and nothing else, well before BR-12's 06:00 (ADR-0034 decision
 * 3, measured here). Run with `./gradlew :services:reconciliation:scaleTest`; the size is
 * `-Precon.scale.payments=n` (default 1,000,000). Not part of `test`: it takes minutes.
 */
@Tag("scale")
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "reconciliation.cell=cell-01",
        "reconciliation.auto-run=false",
    ],
)
@Import(MillionPaymentDayTest.Engines::class)
class MillionPaymentDayTest(
    @Autowired val files: FileStore,
    @Autowired val runner: Runner,
    @Autowired val engine: StreamingEngine,
    @Autowired val jdbc: JdbcClient,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "reconciliation_scale_test")
            registry.add("reconciliation.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
        }
    }

    @TestConfiguration
    class Engines {
        @Bean
        @Primary
        fun streamingEngine() = StreamingEngine()
    }

    private fun seconds(start: Long) = Duration.ofNanos(System.nanoTime() - start).toMillis() / 1000.0

    @Test
    fun `V-6 a day of a million payments reconciles with every seeded break found and nothing else`() {
        val size = System.getProperty("recon.scale.payments", "1000000").toInt()
        val date = LocalDate.parse("2026-12-09")
        val dir = Files.createTempDirectory("recon-day-")
        try {
            var t = System.nanoTime()
            val day = SimulatedDay(size, date, dir).write()
            val generated = seconds(t)
            engine.export = day.facepal

            t = System.nanoTime()
            Files.newInputStream(day.iburaq).use { files.load("sbkb", date, "iburaq", "scale-iburaq", it) }
            Files.newInputStream(day.bank).use { files.load("sbkb", date, "bank", "scale-bank", it) }
            val loaded = seconds(t)

            t = System.nanoTime()
            val run = runner.runNow("sbkb", date)
            val reconciled = seconds(t)

            val found =
                jdbc
                    .sql("SELECT end_to_end_id, kind FROM recon_breaks WHERE run_id = :r")
                    .param("r", run.id)
                    .query { rs, _ -> rs.getString(1) to rs.getString(2) }
                    .list()
                    .toMap()
            val mb = { p: Path -> Files.size(p) / (1 shl 20) }
            println(
                "V.6 day of $size: files ${mb(day.facepal)} + ${mb(day.iburaq)} + ${mb(day.bank)} MiB; " +
                    "generated ${generated}s, loaded ${loaded}s, reconciled ${reconciled}s; " +
                    "matched ${run.matched}, breaks ${run.breaks}, carried ${run.carried}, engine calls ${engine.calls.get()}; " +
                    "heap used ${(Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) shr 20} MiB",
            )

            assertEquals("BREAKS", run.status, run.error)
            assertEquals(day.expected, found, "exactly the seeded breaks, each of its kind")
            assertEquals(day.expected.size, run.breaks)
            assertEquals(day.normal + day.refunds, run.matched)
            assertEquals(day.carried, run.carried)
            assertEquals(day.normal.toLong(), engine.finalised.get(), "every matched payment finalised once")
            assertTrue(day.expected.values.toSet().containsAll(Matcher.BREAK_KINDS), "every kind of break was seeded")
            // BR-12: files arrive after midnight and reports go out at 06:00. A bank's day must leave
            // most of that window free for reruns; 30 minutes is the budget (ADR-0034).
            assertTrue(loaded + reconciled < 30 * 60, "the day took ${loaded + reconciled}s")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
