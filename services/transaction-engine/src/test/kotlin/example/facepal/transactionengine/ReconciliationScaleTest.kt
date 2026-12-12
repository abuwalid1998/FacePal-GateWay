package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import java.io.File
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Executors

/**
 * V.6, the engine's side of a big day (ADR-0034): the export of a bank's CREDITED payments and
 * the outcomes that make them FINAL (billed, audited, published), at scale. The payments are
 * written straight into the table as CREDITED; how they got there is EngineTest's business.
 * Run with `./gradlew :services:transaction-engine:scaleTest`; `-Pengine.scale.payments=n`
 * (default 50,000) and `-Pengine.scale.parallel=n` (outcome batches in flight, default 1).
 */
@Tag("scale")
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
        "logging.level.example.facepal.transactionengine.payments.Payments=WARN",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class)
class ReconciliationScaleTest(@Autowired val mvc: MockMvc, @Autowired val jdbc: JdbcClient, @Autowired val mapper: ObjectMapper) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_scale_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    private fun seconds(start: Long) = Duration.ofNanos(System.nanoTime() - start).toMillis() / 1000.0

    private fun count(sql: String): Int = jdbc.sql(sql).query(Int::class.java).single()

    @Test
    fun `V-6 the engine exports a big day and finalises every matched payment once, billed and published`() {
        val size = System.getProperty("engine.scale.payments", "50000").toInt()
        val parallel = System.getProperty("engine.scale.parallel", "1").toInt()
        var t = System.nanoTime()
        jdbc
            .sql(
                """
                INSERT INTO payments (id, request_id, tenant_id, merchant_tenant_id, merchant_id, terminal_id, amount, currency,
                                      status, end_to_end_id, step_up_confirmed, sent_at, created_at, updated_at)
                SELECT 'pay_s' || lpad(i::text, 12, '0'), 'rq_s' || lpad(i::text, 12, '0'), 'sbkb', 'sbka', 'mer_001',
                       'term_001_01', ((1 + i % 50000) / 100.0 + 1)::numeric(12, 2)::text, 'ILS', 'CREDITED',
                       'FPL20261209' || lpad(i::text, 16, '0'), FALSE,
                       timestamptz '2026-12-09 00:01:00+00' + (i % 80000) * interval '1 second',
                       timestamptz '2026-12-09 00:00:00+00', timestamptz '2026-12-09 00:01:00+00'
                  FROM generate_series(1, :n) AS i
                """.trimIndent(),
            ).param("n", size)
            .update()
        jdbc
            .sql(
                """
                INSERT INTO payment_transitions (id, payment_id, seq, tenant_id, from_status, to_status, at)
                SELECT 'ptr_s' || lpad(i::text, 12, '0'), 'pay_s' || lpad(i::text, 12, '0'), 1, 'sbkb', NULL, 'CREDITED',
                       timestamptz '2026-12-09 00:01:00+00'
                  FROM generate_series(1, :n) AS i
                """.trimIndent(),
            ).param("n", size)
            .update()
        jdbc.sql("ANALYZE payments").update()
        val seeded = seconds(t)

        t = System.nanoTime()
        val res =
            mvc
                .get("/internal/v1/reconciliation/records") {
                    header("X-FacePal-Tenant", "sbkb")
                    param("from", "2026-12-08T00:00:00Z")
                    param("to", "2026-12-10T00:10:00Z")
                }.andReturn()
        val csv = mvc.perform(asyncDispatch(res)).andReturn().response.contentAsByteArray
        val exported = seconds(t)
        assertEquals(size + 1, csv.count { it == '\n'.code.toByte() }, "a header and every CREDITED payment")

        t = System.nanoTime()
        val ids = (1..size).map { "pay_s" + it.toString().padStart(12, '0') }
        val pool = Executors.newFixedThreadPool(parallel)
        try {
            ids
                .chunked(1000)
                .map { batch ->
                    pool.submit {
                        mvc.post("/internal/v1/reconciliation/outcomes") {
                            header("X-FacePal-Tenant", "sbkb")
                            header("Idempotency-Key", UUID.randomUUID().toString())
                            contentType = MediaType.APPLICATION_JSON
                            content =
                                mapper.writeValueAsString(mapOf("run_id" to "rcr_scale", "final" to batch, "breaks" to emptyList<Any>()))
                        }.andExpect { status { isOk() } }
                    }
                }.forEach { it.get() }
        } finally {
            pool.shutdown()
        }
        val finalised = seconds(t)

        val rate = size / finalised
        println(
            "V.6 engine, $size payments: seeded ${seeded}s, exported ${exported}s (${csv.size shr 20} MiB), " +
                "finalised ${finalised}s with $parallel in flight = ${rate.toInt()}/s; a million would take " +
                "${(1_000_000 / rate / 60).toInt()} min",
        )
        assertEquals(size, count("SELECT count(*) FROM payments WHERE status = 'FINAL'"))
        assertEquals(size, count("SELECT count(*) FROM payment_fees"))
        assertEquals(size, count("SELECT count(*) FROM outbox WHERE event_type = 'PAYMENT_FINAL'"))
        assertEquals(size, count("SELECT count(*) FROM payment_transitions WHERE to_status = 'FINAL'"))
    }
}
