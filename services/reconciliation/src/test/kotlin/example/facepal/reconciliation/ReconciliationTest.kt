package example.facepal.reconciliation

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestMethodOrder
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.http.MediaType
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.io.InputStream
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** The engine as reconciliation sees it: records out, outcomes in (its own tests cover the real one). */
class FakeEngine : Engine {
    data class Rec(
        val kind: String,
        val paymentId: String,
        val e2e: String,
        val amount: String,
        val currency: String,
        var status: String,
        val settledAt: Instant?,
        val rail: String = "bank",
    )

    val records = ConcurrentHashMap<String, Rec>()
    val calls = CopyOnWriteArrayList<Pair<String, Outcomes>>()
    val exceptions = ConcurrentHashMap<String, String>()

    /** The engine cannot be reached while this is set. */
    @Volatile var down = false

    /** The engine refuses outcomes while this is set (its export still works). */
    @Volatile var outcomesDown = false

    override fun records(tenant: String, from: Instant, to: Instant, rail: String, read: (InputStream) -> Unit) {
        if (down) throw EngineUnavailable("records: 503")
        val csv = StringBuilder(Parsers.FACEPAL_HEADER).append('\n')
        for (r in records.values.filter { it.rail == rail }.sortedBy { it.e2e }) {
            csv.append(
                listOf(r.kind, r.paymentId, r.e2e, r.amount, r.currency, r.status, r.settledAt?.toString() ?: "").joinToString(","),
            ).append('\n')
        }
        read(csv.toString().byteInputStream())
    }

    override fun apply(tenant: String, outcomes: Outcomes, idempotencyKey: String): Applied {
        if (outcomesDown) throw EngineUnavailable("outcomes: 503")
        calls += idempotencyKey to outcomes
        val byPayment = records.values.filter { it.kind == "payment" }.associateBy { it.paymentId }
        val finalised = mutableListOf<String>()
        val unchanged = mutableListOf<String>()
        val refused = mutableListOf<String>()
        for (id in outcomes.final) {
            val r = byPayment[id]
            when {
                r == null -> refused += id
                r.status == "CREDITED" -> {
                    r.status = "FINAL"
                    finalised += id
                }
                else -> unchanged += id
            }
        }
        val ex = mutableMapOf<String, String>()
        for (b in outcomes.breaks) {
            if (byPayment[b.paymentId] ==
                null
            ) {
                refused += b.paymentId
            } else {
                ex[b.paymentId] = exceptions.computeIfAbsent(b.paymentId) { "ex_$it" }
            }
        }
        return Applied(finalised, unchanged, refused, ex)
    }
}

/**
 * Stage V's proof in small (ADR-0034): a day of payments with known breaks of every kind, each
 * found and nothing else; reruns change nothing; files are refused whole; the next day picks up
 * what was carried and does not report again what an earlier day reported.
 */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "reconciliation.batch-size=100",
        "reconciliation.cell=cell-01",
    ],
)
@AutoConfigureMockMvc
@Import(ReconciliationTest.Fakes::class)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class ReconciliationTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val engine: FakeEngine,
    @Autowired val runner: Runner,
    @Autowired val jdbc: JdbcClient,
) {
    companion object {
        const val DAY = "2026-12-09"
        const val NEXT = "2026-12-10"

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "reconciliation_test")
            registry.add("reconciliation.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
        }

        /** What the seeded day must produce, by end-to-end ID. */
        val expected = mutableMapOf<String, String>()
        val carried = mutableListOf<String>()
        val normal = mutableListOf<String>()
        val iburaq = StringBuilder(Parsers.IBURAQ_HEADER).append('\n')
        val bank = StringBuilder(Parsers.BANK_HEADER).append('\n')
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun fakeEngine() = FakeEngine()
    }

    private var n = 0

    private fun e2e(): String = "FPL20261209" + "%016d".format(++n)

    private fun at(time: String, day: String = DAY) = "${day}T${time}Z"

    private fun pay(
        e2e: String,
        amount: String = "23.40",
        status: String = "CREDITED",
        settled: String? = at("10:00:00"),
        kind: String = "payment",
    ) {
        engine.records[e2e] = FakeEngine.Rec(kind, "pay_" + e2e.takeLast(8), e2e, amount, "ILS", status, settled?.let { Instant.parse(it) })
    }

    private fun ib(
        e2e: String,
        amount: String = "23.40",
        status: String = "ACSC",
        debtor: String = "SBKBPS22",
        currency: String = "ILS",
        time: String = "10:00:00",
        to: StringBuilder = iburaq,
        day: String = DAY,
    ) {
        to.append("$e2e,TX$e2e,$debtor,SBKAPS22,$amount,$currency,$status,${if (status == "RJCT") "AC04" else ""},${at(time, day)}\n")
    }

    private fun bk(e2e: String, amount: String = "23.40", status: String = "BOOKED", to: StringBuilder = bank, day: String = DAY) {
        to.append("$e2e,$amount,ILS,$status,${at("10:00:00", day)}\n")
    }

    private fun upload(
        date: String,
        source: String,
        body: String,
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
    ): ResultActionsDsl = mvc.put("/internal/v1/reconciliation/files/$date/$source") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        contentType = MediaType("text", "csv")
        content = body.toByteArray()
    }

    private fun awaitRun(date: String): Run {
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            val r = runner.findByDate("sbkb", java.time.LocalDate.parse(date))
            if (r != null && r.status != "RUNNING") return r
            check(System.currentTimeMillis() < deadline) { "run of $date did not finish" }
            Thread.sleep(50)
        }
    }

    private fun breaks(runId: String): List<Map<String, Any?>> {
        val all = mutableListOf<Map<String, Any?>>()
        var cursor: String? = null
        do {
            val page: Map<String, Any?> =
                mapper.readValue(
                    mvc
                        .get("/internal/v1/reconciliation/breaks") {
                            header("X-FacePal-Tenant", "sbkb")
                            param("run_id", runId)
                            param("limit", "7")
                            cursor?.let { param("cursor", it) }
                        }.andExpect { status { isOk() } }
                        .andReturn()
                        .response.contentAsString,
                )
            @Suppress("UNCHECKED_CAST")
            all += page["items"] as List<Map<String, Any?>>
            cursor = page["next_cursor"] as String?
        } while (cursor != null)
        return all
    }

    @Test
    @Order(1)
    fun `a seeded day, then every break is found and nothing else`() {
        repeat(1200) {
            val e = e2e()
            pay(e)
            ib(e)
            bk(e)
            normal += e
        }
        fun seed(kind: String, count: Int, plant: (String) -> Unit) = repeat(count) {
            val e = e2e()
            plant(e)
            expected[e] = kind
        }
        seed("missing_in_iburaq", 5) {
            pay(it)
            bk(it)
        }
        seed("missing_in_iburaq", 2) {
            pay(it)
            ib(it, status = "RJCT")
            bk(it)
        }
        seed("missing_in_iburaq", 2) {
            pay(it, status = "REJECTED")
            ib(it, status = "RJCT")
            bk(it)
        } // only the bank booked it
        seed("missing_in_facepal", 4) {
            ib(it)
            bk(it)
        }
        seed("missing_in_facepal", 2) {
            pay(it, status = "REJECTED")
            ib(it)
            bk(it)
        }
        seed("missing_in_bank", 3) {
            pay(it)
            ib(it)
        }
        seed("missing_in_bank", 1) {
            pay(it)
            ib(it)
            bk(it, status = "REJECTED")
        }
        seed("amount_differs", 3) {
            pay(it)
            ib(it, amount = "23.41")
            bk(it)
        }
        seed("amount_differs", 1) {
            pay(it)
            ib(it, currency = "USD")
            bk(it)
        }
        seed("amount_differs", 1) {
            pay(it)
            ib(it)
            bk(it, amount = "2.34")
        }
        // Not breaks: FacePal learned of these just before midnight; iBURAQ has them tomorrow.
        repeat(3) {
            val e = e2e()
            pay(e, settled = at("23:55:00"))
            bk(e)
            carried += e
        }
        // Not breaks: refused everywhere, refunds that match, and traffic that is not FacePal's.
        repeat(10) {
            val e = e2e()
            pay(e, status = "REJECTED")
            ib(e, status = "RJCT")
            bk(e, status = "REJECTED")
        }
        repeat(2) {
            val e = e2e()
            pay(e, amount = "5.00", status = "COMPLETED", kind = "refund")
            ib(e, amount = "5.00")
            bk(e, amount = "5.00")
        }
        repeat(20) { ib(e2e(), debtor = "SBKAPS22") }
        repeat(20) { ib("BANK" + "%011d".format(it)) }

        upload(DAY, "iburaq", iburaq.toString()).andExpect {
            status { isCreated() }
            jsonPath("$.rows") { value(1271) } // every row, ours or not
            jsonPath("$.kept") { value(1231) } // FacePal transfers sbkb paid
        }
        assertNull(runner.findByDate("sbkb", java.time.LocalDate.parse(DAY)), "waits for the bank's records")
        upload(DAY, "bank", bank.toString()).andExpect { status { isCreated() } }

        val run = awaitRun(DAY)
        assertEquals("BREAKS", run.status, run.error)
        assertEquals(expected.size, run.breaks)
        assertEquals(1200 + 2, run.matched)
        assertEquals(3, run.carried)

        val found = breaks(run.id).associate { it["end_to_end_id"] as String to it }
        assertEquals(expected, found.mapValues { it.value["kind"] }, "exactly the seeded breaks, each of its kind")
        val unknown = found.values.filter { it["payment_id"] == null }
        assertEquals(4, unknown.size, "transfers FacePal never made have no payment and no EX-07")
        assertTrue(unknown.all { it["exception_id"] == null && it["reason"] == "facepal=none" })
        found.values.filter { it["payment_id"] != null }.forEach { assertEquals("ex_${it["payment_id"]}", it["exception_id"]) }
        assertEquals(
            "iburaq=RJCT bank=BOOKED",
            found.values.first {
                it["kind"] == "missing_in_iburaq" &&
                    (it["reason"] as String).startsWith("iburaq=RJCT")
            }["reason"],
        )

        val finals = engine.calls.flatMap { it.second.final }
        assertEquals(normal.map { "pay_" + it.takeLast(8) }.toSet(), finals.toSet(), "every matched payment, and only those, finalised")
        assertTrue(engine.calls.size > 1, "outcomes go in batches")
        assertTrue(engine.calls.all { it.second.final.size + it.second.breaks.size <= 100 })
        assertTrue(normal.all { engine.records.getValue(it).status == "FINAL" })

        // ADR-0038: the run and each break, published through the outbox for the lakehouse.
        val finished = events(run.id, "RECONCILIATION_RUN_FINISHED").single()
        assertEquals(
            mapOf<String, Any?>(
                "tenant_id" to "sbkb",
                "run_id" to run.id,
                "attempt" to 1,
                "business_date" to DAY,
                "status" to "BREAKS",
                "facepal_records" to run.facepalRecords,
                "matched" to run.matched,
                "breaks" to run.breaks,
                "carried" to 3,
                "error" to null,
            ),
            finished.filterKeys { it in runFields },
        )
        val published = events(run.id, "RECONCILIATION_BREAK_FOUND")
        assertEquals(expected, published.associate { it["end_to_end_id"] as String to it["kind"] }, "one event per break")
        assertTrue(published.all { it["attempt"] == 1 && it["business_date"] == DAY && it["currency"] == "ILS" && it["amount"] != null })
        published.forEach { e -> assertEquals(found.getValue(e["end_to_end_id"] as String)["exception_id"], e["exception_id"]) }
        assertTrue(
            published.flatMap { it.keys }.none { it.contains("account") || it.contains("iban") || it.contains("name") },
            "IDs, codes and amounts only",
        )
    }

    private val runFields =
        setOf("tenant_id", "run_id", "attempt", "business_date", "status", "facepal_records", "matched", "breaks", "carried", "error")

    /** The outbox's events of [runId] of [type], keyed by the run ID (ADR-0038). */
    private fun events(runId: String, type: String): List<Map<String, Any?>> = jdbc
        .sql(
            "SELECT payload FROM outbox WHERE topic = 'facepal.reconciliation.v1' AND aggregate_id = :id AND event_type = :t " +
                "ORDER BY created_at, id",
        )
        .param("id", runId)
        .param("t", type)
        .query(String::class.java)
        .list()
        .map { mapper.readValue(it) }

    @Test
    @Order(2)
    fun `a rerun of the day finds the same breaks and changes nothing in the engine`() {
        val before = awaitRun(DAY)
        val callsBefore = engine.calls.size
        val again = runner.runNow("sbkb", java.time.LocalDate.parse(DAY))
        assertEquals(before.id, again.id)
        assertEquals(2, again.attempt)
        assertEquals(before.breaks, again.breaks)
        assertEquals(before.matched, again.matched)
        assertEquals(expected, breaks(again.id).associate { it["end_to_end_id"] as String to it["kind"] })
        val rerunCalls = engine.calls.drop(callsBefore)
        assertTrue(rerunCalls.isNotEmpty() && rerunCalls.all { it.first.startsWith("${again.id}-a2-") }, "new keys for the new attempt")
        assertTrue(rerunCalls.all { it.second.final.isEmpty() }, "FINAL payments are matched again, not finalised again")
        assertEquals(engine.exceptions.size, rerunCalls.flatMap { it.second.breaks }.size, "the same EX-07s, asked again")
        assertEquals(listOf(1, 2), events(again.id, "RECONCILIATION_RUN_FINISHED").map { it["attempt"] }, "each attempt is published")
        assertEquals(before.breaks, events(again.id, "RECONCILIATION_BREAK_FOUND").count { it["attempt"] == 2 })
    }

    @Test
    @Order(3)
    fun `files are refused whole, and a reconciled date keeps its files`() {
        upload(DAY, "iburaq", iburaq.toString()).andExpect { status { isOk() } } // the same bytes: a repeat
        upload(DAY, "iburaq", iburaq.toString() + "FPLX,T,SBKBPS22,SBKAPS22,1.00,ILS,ACSC,,${at("11:00:00")}\n").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("FILE_ALREADY_RECONCILED") }
        }
        val bad =
            Parsers.BANK_HEADER +
                "\nFPL1,1.00,ILS,BOOKED,${at("10:00:00", "2026-12-11")}\nFPL2,1.0,ILS,BOOKED,${at("10:00:00", "2026-12-11")}\n"
        upload("2026-12-11", "bank", bad).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_FILE") }
            jsonPath("$.detail") { value("line 3: amount") }
        }
        assertEquals(
            0,
            jdbc.sql("SELECT count(*) FROM recon_files WHERE business_date = '2026-12-11'").query(Int::class.java).single(),
            "nothing half loaded",
        )
        upload("2026-12-11", "bank", Parsers.BANK_HEADER + "\n", key = "k-1").andExpect { status { isCreated() } }
        upload("2026-12-11", "iburaq", Parsers.IBURAQ_HEADER + "\n", key = "k-1").andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("IDEMPOTENCY_KEY_REUSED") }
        }
        upload(DAY, "bank", bank.toString(), tenant = "sbkz").andExpect { status { isNotFound() } }
        upload(DAY, "ledger", bank.toString()).andExpect { status { isNotFound() } }
        mvc.post("/internal/v1/reconciliation/runs") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", UUID.randomUUID().toString())
            contentType = MediaType.APPLICATION_JSON
            content = """{"business_date":"2026-12-12"}"""
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("FILES_MISSING") }
        }
    }

    @Test
    @Order(4)
    fun `the next day matches what was carried and does not report an earlier day's breaks again`() {
        val ib2 = StringBuilder(Parsers.IBURAQ_HEADER).append('\n')
        val bk2 = StringBuilder(Parsers.BANK_HEADER).append('\n')
        carried.forEach { ib(it, to = ib2, day = NEXT, time = "00:00:01") }
        val fresh = e2e()
        pay(fresh, settled = at("09:00:00", NEXT))
        ib(fresh, to = ib2, day = NEXT, time = "09:00:00")
        bk(fresh, to = bk2, day = NEXT)
        upload(NEXT, "iburaq", ib2.toString()).andExpect { status { isCreated() } }
        upload(NEXT, "bank", bk2.toString()).andExpect { status { isCreated() } }
        val run = awaitRun(NEXT)
        // The carried payments match today's iBURAQ file and yesterday's bank records; yesterday's
        // breaks and matches, all still on the bank's side, are not reported again.
        assertEquals(emptyList<Any>(), breaks(run.id))
        assertEquals("MATCHED", run.status)
        assertEquals(carried.size + 1, run.matched)
        assertTrue(carried.all { engine.records.getValue(it).status == "FINAL" })
        assertNotNull(run.finishedAt)
        assertEquals("FINAL", engine.records.getValue(fresh).status)

        val list: Map<String, Any?> =
            mapper.readValue(
                mvc
                    .get("/internal/v1/reconciliation/runs") {
                        header("X-FacePal-Tenant", "sbkb")
                        param("limit", "1")
                    }.andExpect { status { isOk() } }
                    .andReturn()
                    .response.contentAsString,
            )
        @Suppress("UNCHECKED_CAST")
        assertEquals(NEXT, (list["items"] as List<Map<String, Any?>>).single()["business_date"])
        assertNotNull(list["next_cursor"])
        mvc.get("/internal/v1/reconciliation/runs/${run.id}") { header("X-FacePal-Tenant", "sbka") }.andExpect { status { isNotFound() } }
    }

    @Test
    @Order(6)
    fun `ADR-0037 the dashboard reads the bank's runs and one run's breaks through gateway-api's path`() {
        fun page(path: String, tenant: String, vararg q: Pair<String, String>): Map<String, Any?> = mapper.readValue(
            mvc
                .get("/internal/gateway/v1/reconciliation/$path") {
                    header("X-FacePal-Tenant", tenant)
                    q.forEach { (k, v) -> param(k, v) }
                }.andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString,
        )

        @Suppress("UNCHECKED_CAST")
        fun items(p: Map<String, Any?>) = p["items"] as List<Map<String, Any?>>
        val runs = items(page("runs", "sbkb"))
        assertEquals(listOf(NEXT, DAY), runs.map { it["business_date"] }, "newest first")
        val first = runs.last()
        assertEquals("BREAKS", first["status"])
        val seeded = items(page("breaks", "sbkb", "run_id" to first["id"] as String, "limit" to "200"))
        assertEquals(first["breaks"], seeded.size)
        assertTrue(seeded.all { it["run_id"] == first["id"] && it["kind"] in expected.values })
        assertEquals(emptyList<Any>(), items(page("runs", "sbka")), "another bank sees none of them")
        assertEquals(emptyList<Any>(), items(page("breaks", "sbka", "run_id" to first["id"] as String)))
    }

    @Test
    @Order(7)
    fun `ADR-0038 a run the engine cannot serve is published as FAILED with its code`() {
        val date = "2026-12-01"
        val ibFile = StringBuilder(Parsers.IBURAQ_HEADER).append('\n')
        val bankFile = StringBuilder(Parsers.BANK_HEADER).append('\n')
        val e = e2e()
        ib(e, to = ibFile, day = date)
        bk(e, to = bankFile, day = date)
        engine.down = true
        try {
            upload(date, "iburaq", ibFile.toString()).andExpect { status { isCreated() } }
            upload(date, "bank", bankFile.toString()).andExpect { status { isCreated() } }
            val run = awaitRun(date)
            assertEquals("FAILED", run.status)
            assertEquals("ENGINE_UNAVAILABLE", run.error)
            val f = events(run.id, "RECONCILIATION_RUN_FINISHED").single()
            assertEquals(listOf("FAILED", "ENGINE_UNAVAILABLE", date, 1), listOf(f["status"], f["error"], f["business_date"], f["attempt"]))
            assertTrue(events(run.id, "RECONCILIATION_BREAK_FOUND").isEmpty())
        } finally {
            engine.down = false
        }
    }

    @Test
    @Order(8)
    fun `V-6 a batch the engine refuses while others are in flight fails the run with its code`() {
        val date = "2026-12-02"
        val ibFile = StringBuilder(Parsers.IBURAQ_HEADER).append('\n')
        val bankFile = StringBuilder(Parsers.BANK_HEADER).append('\n')
        repeat(450) {
            val e = e2e()
            pay(e, settled = at("10:00:00", date))
            ib(e, to = ibFile, day = date)
            bk(e, to = bankFile, day = date)
        }
        engine.outcomesDown = true
        try {
            upload(date, "iburaq", ibFile.toString()).andExpect { status { isCreated() } }
            upload(date, "bank", bankFile.toString()).andExpect { status { isCreated() } }
            val run = awaitRun(date)
            assertEquals("FAILED", run.status)
            assertEquals("ENGINE_UNAVAILABLE", run.error)
        } finally {
            engine.outcomesDown = false
        }
    }
}
