package example.facepal.reconciliation

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.LocalPostgres
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.put
import java.io.File
import java.io.InputStream
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/** The token service as reconciliation sees it: a bank's settled lines per day, or why not. */
class FakeSettlements : Settlements {
    val files = ConcurrentHashMap<String, String>()
    val problems = ConcurrentHashMap<String, String>()
    var asked = 0

    override fun fetch(tenant: String, date: LocalDate, read: (InputStream) -> Unit): Settlements.Answer {
        if (tenant != "sbkb") return Settlements.Answer.None
        asked++
        problems[date.toString()]?.let { return Settlements.Answer.NotYet(it) }
        val body = files[date.toString()] ?: return Settlements.Answer.None
        read(body.byteInputStream())
        return Settlements.Answer.Read
    }
}

class SettableClock(@Volatile var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneId.of("UTC")

    override fun withZone(zone: ZoneId) = this

    override fun instant() = now
}

/** EX-07 for cards (ADR-0078): FacePal's card payments against what the acquirers settled. */
@SpringBootTest(properties = ["management.server.port=", "management.tracing.enabled=false", "reconciliation.cell=cell-01"])
@AutoConfigureMockMvc
@Import(CardSettlementTest.Fakes::class)
class CardSettlementTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val engine: FakeEngine,
    @Autowired val settlements: FakeSettlements,
    @Autowired val clock: SettableClock,
    @Autowired val cards: CardRuns,
    @Autowired val runner: Runner,
    @Autowired val jdbc: JdbcClient,
) {
    companion object {
        val DAY: LocalDate = LocalDate.parse("2027-02-10")

        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "reconciliation_cards_test")
            registry.add("reconciliation.tenants-dir") { File(System.getProperty("facepal.root"), "tenants").path }
        }
    }

    @TestConfiguration
    class Fakes {
        @Bean
        @Primary
        fun fakeEngine() = FakeEngine()

        @Bean
        @Primary
        fun fakeSettlements() = FakeSettlements()

        @Bean
        @Primary
        fun settableClock() = SettableClock(Instant.parse("2027-02-11T02:00:00Z"))
    }

    @BeforeEach
    fun reset() {
        for (t in listOf("recon_runs", "recon_files", "recon_matched")) jdbc.sql("DELETE FROM $t").update()
        jdbc.sql("DELETE FROM outbox").update()
        engine.records.clear()
        engine.calls.clear()
        engine.exceptions.clear()
        settlements.files.clear()
        settlements.problems.clear()
        settlements.asked = 0
        clock.now = Instant.parse("2027-02-11T02:00:00Z")
    }

    private fun id(n: Int) = "pay_%026d".format(n)

    private fun e2e(n: Int) = "FPL20270210%016d".format(n)

    private fun pay(n: Int, status: String = "CREDITED", at: String = "2027-02-10T10:00:00Z", rail: String = "card") {
        engine.records[e2e(n)] = FakeEngine.Rec("payment", id(n), e2e(n), "23.40", "ILS", status, Instant.parse(at), rail)
    }

    private fun settled(day: LocalDate, vararg lines: Pair<Int, String>) {
        settlements.files[day.toString()] =
            (listOf(Parsers.ACQUIRER_HEADER) + lines.map { (n, amount) -> "${e2e(n)},${id(n)},$amount,ILS,${day}T01:00:00Z" })
                .joinToString("\n", postfix = "\n")
    }

    private fun breaks(run: Run) =
        jdbc.sql("SELECT payment_id || ' ' || kind || ' ' || reason FROM recon_breaks WHERE run_id = ? ORDER BY 1")
            .param(run.id).query(String::class.java).list()

    @Test
    fun `EX-07 every seeded card break is found and nothing else, and the rest become FINAL`() {
        val lines = (1..2500).map { it to "23.40" }.toMutableList()
        (1..2500).forEach { pay(it) }
        pay(3001) // the acquirer paid less
        lines += 3001 to "23.04"
        pay(3002, "DECLINED") // settled although declined
        lines += 3002 to "23.40"
        lines += 3003 to "5.00" // FacePal has no such payment for the bank
        pay(3004, at = "2027-02-05T10:00:00Z") // five days old and still not settled
        pay(3005) // yesterday's: it settles tomorrow
        pay(3006, rail = "bank") // an account payment is not the acquirer's business
        settled(DAY, *lines.toTypedArray())

        cards.sweep()
        val run = runner.findByDate("sbkb", DAY, Runner.CARD)!!
        assertEquals("BREAKS", run.status, run.error)
        assertEquals(listOf(2500, 4, 1), listOf(run.matched, run.breaks, run.carried))
        val found = breaks(run)
        assertEquals(
            setOf(
                "${id(3001)} amount_differs amount",
                "${id(3002)} missing_in_facepal facepal=DECLINED",
                "${id(3004)} missing_in_acquirer acquirer=none",
            ),
            found.filterNotNull().toSet(),
        )
        assertEquals("FINAL", engine.records.getValue(e2e(1)).status)
        assertEquals("CREDITED", engine.records.getValue(e2e(3006)).status)
        assertNull(runner.findByDate("sbkb", DAY), "the bank run of the day is its own")

        // The next day's file settles what was carried, and yesterday's breaks are not raised again.
        clock.now = Instant.parse("2027-02-12T02:00:00Z")
        settled(DAY.plusDays(1), 3005 to "23.40")
        cards.sweep()
        val next = runner.findByDate("sbkb", DAY.plusDays(1), Runner.CARD)!!
        assertEquals(listOf("MATCHED", 1, 0), listOf(next.status, next.matched, next.breaks))

        val again = runner.runNow("sbkb", DAY, Runner.CARD)
        assertEquals(listOf(2500, 4), listOf(again.matched, again.breaks), "a rerun finds the same")
    }

    @Test
    fun `BR-12 an acquirer that is late is asked again, and shown as a failed run from six in the morning`() {
        pay(1)
        settlements.problems[DAY.toString()] = "SETTLEMENT_NOT_READY"
        cards.sweep()
        assertNull(runner.findByDate("sbkb", DAY, Runner.CARD), "at two in the morning it may still come")
        clock.now = Instant.parse("2027-02-11T06:00:00Z")
        cards.sweep()
        cards.sweep()
        mvc.post("/internal/v1/reconciliation/runs") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", "by-hand")
            contentType = MediaType.APPLICATION_JSON
            content = """{"business_date":"$DAY","rail":"card"}"""
        }.andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("SETTLEMENT_NOT_READY") }
        }
        val failed = runner.findByDate("sbkb", DAY, Runner.CARD)!!
        assertEquals(listOf("FAILED", "SETTLEMENT_NOT_READY", 1), listOf(failed.status, failed.error, failed.attempt))
        val events = jdbc.sql(
            "SELECT count(*) FROM outbox WHERE payload LIKE '%SETTLEMENT_NOT_READY%' AND payload LIKE '%\"rail\":\"card\"%'",
        )
        assertEquals(1, events.query(Int::class.java).single(), "said once")

        settlements.problems.clear()
        settled(DAY, 1 to "23.40")
        cards.sweep()
        assertEquals("MATCHED", runner.findByDate("sbkb", DAY, Runner.CARD)!!.status)
        val asked = settlements.asked
        cards.reconcile("sbkb", DAY)
        assertEquals(asked, settlements.asked, "a finished day is not asked for again")
    }

    @Test
    fun `ADR-0078 a bank whose cards paid nobody has no card run`() {
        cards.sweep()
        assertNull(runner.findByDate("sbkb", DAY, Runner.CARD))
    }

    @Test
    fun `ADR-0037 the runs of a date are both listed, page by page, the bank's first`() {
        settled(DAY)
        cards.sweep()
        for (source in listOf("iburaq", "bank")) {
            mvc.put("/internal/v1/reconciliation/files/$DAY/$source") {
                header("X-FacePal-Tenant", "sbkb")
                header("Idempotency-Key", "k-$source")
                contentType = MediaType("text", "csv")
                content = (if (source == "bank") Parsers.BANK_HEADER else Parsers.IBURAQ_HEADER) + "\n"
            }.andExpect { status { isCreated() } }
        }
        val rails = mutableListOf<String>()
        var cursor: String? = null
        do {
            val page = mapper.readTree(
                mvc.get("/internal/gateway/v1/reconciliation/runs") {
                    header("X-FacePal-Tenant", "sbkb")
                    param("limit", "1")
                    cursor?.let { param("cursor", it) }
                }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
            )
            rails += page["items"].map { it["rail"].asText() }
            cursor = page["next_cursor"].takeIf { !it.isNull }?.asText()
        } while (cursor != null)
        assertEquals(listOf("bank", "card"), rails)
    }
}
