package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.refunds.Refunds
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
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
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch
import java.io.File
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** What reconciliation reads from the engine and writes back to it (ADR-0034). */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@Import(EngineTest.Fakes::class)
class ReconciliationRecordsTest(
    @Autowired val mvc: MockMvc,
    @Autowired val jdbc: JdbcClient,
    @Autowired val mapper: ObjectMapper,
    @Autowired val payments: Payments,
    @Autowired val refunds: Refunds,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_recon_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    @BeforeEach
    fun reset() = bank.reset()

    private fun paid(outcome: String? = "CREDITED", amount: String = "87.50"): String {
        clock.advance(Duration.ofMinutes(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to amount,
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        if (outcome != null) result(pay, outcome)
        return pay
    }

    private fun result(id: String, status: String) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "br-$id-$status")
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("payment_id" to id, "status" to status, "reason_code" to "AC04"))
    }.andExpect { status { isNoContent() } }

    private fun records(tenant: String, from: Instant, to: Instant, rail: String? = null): List<Map<String, String>> {
        val res =
            mvc
                .get("/internal/v1/reconciliation/records") {
                    header("X-FacePal-Tenant", tenant)
                    param("from", from.toString())
                    param("to", to.toString())
                    rail?.let { param("rail", it) }
                }.andReturn()
        val csv = mvc.perform(asyncDispatch(res)).andReturn()
        assertEquals(200, csv.response.status)
        assertTrue(csv.response.contentType!!.startsWith("text/csv"))
        val lines = csv.response.contentAsString.trimEnd('\n').split('\n')
        val header = lines.first().split(',')
        assertEquals(listOf("kind", "payment_id", "end_to_end_id", "amount", "currency", "status", "settled_at"), header)
        return lines.drop(1).map { line -> header.zip(line.split(',')).toMap() }
    }

    private fun outcomes(body: Map<String, Any?>, tenant: String = "sbkb", key: String = UUID.randomUUID().toString()): ResultActionsDsl =
        mvc.post("/internal/v1/reconciliation/outcomes") {
            header("X-FacePal-Tenant", tenant)
            header("Idempotency-Key", key)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }

    private fun answer(r: ResultActionsDsl): Map<String, Any?> = mapper.readValue(
        r.andExpect {
            status { isOk() }
        }.andReturn().response.contentAsString,
    )

    private fun status(id: String): String =
        jdbc.sql("SELECT status FROM payments WHERE id = :id").param("id", id).query(String::class.java).single()

    private fun e2e(id: String): String =
        jdbc.sql("SELECT end_to_end_id FROM payments WHERE id = :id").param("id", id).query(String::class.java).single()

    @Test
    fun `the export lists the bank's sent payments with their settlement, and nothing of another bank`() {
        val from = clock.instant()
        val credited = paid()
        val rejected = paid("REJECTED")
        val waiting = paid(outcome = null)
        // A card payment (stage T) settles through the acquirer, never iBURAQ: not in the export.
        // The rail is fixed at hand-over; set here directly to stand for one.
        val card = paid()
        jdbc.sql("UPDATE payments SET rail = 'card' WHERE id = :id").param("id", card).update()
        val to = clock.instant().plusSeconds(1)

        val all = records("sbkb", from, to)
        val rows = all.associateBy { it["payment_id"] }
        assertTrue(rows.keys.containsAll(setOf(credited, rejected, waiting)))
        assertTrue(card !in rows.keys, "a card payment is not reconciled against iBURAQ")
        // Others in the export are earlier tests' payments, still CREDITED: never another bank's.
        assertTrue(all.filter { it["payment_id"] !in setOf(credited, rejected, waiting) }.all { it["status"] == "CREDITED" })
        val c = rows.getValue(credited)
        assertEquals("payment", c["kind"])
        assertEquals(e2e(credited), c["end_to_end_id"])
        assertEquals("87.50", c["amount"])
        assertEquals("ILS", c["currency"])
        assertEquals("CREDITED", c["status"])
        assertTrue(Instant.parse(c["settled_at"]) <= to)
        assertEquals("REJECTED", rows.getValue(rejected)["status"])
        assertEquals("SENT", rows.getValue(waiting)["status"])
        assertEquals("", rows.getValue(waiting)["settled_at"])

        assertTrue(records("sbka", from, to).none { it["kind"] == "payment" }, "sbka is only the merchant's bank here")
        // Still CREDITED, so still to reconcile, though sent before the window; the others are not.
        val later = records("sbkb", to, to.plusSeconds(60)).map { it["payment_id"] }
        assertTrue(credited in later && rejected !in later && waiting !in later)
    }

    @Test
    fun `ADR-0078 the card export lists open card payments however old, and what changed in the window`() {
        val before = clock.instant()
        val old = paid()
        val declined = paid("REJECTED")
        val account = paid()
        jdbc.sql("UPDATE payments SET rail = 'card' WHERE id IN (:a, :b)").param("a", old).param("b", declined).update()
        clock.advance(Duration.ofDays(3))
        val from = clock.instant()
        val rows = records("sbkb", from, from.plusSeconds(60), "card").associateBy { it["payment_id"] }
        assertEquals("CREDITED", rows.getValue(old)["status"], "still to settle after three days")
        assertFalse(declined in rows, "refused before the window")
        assertFalse(account in rows, "an account payment settles through iBURAQ")
        assertTrue(records("sbkb", before, from.minusSeconds(86_400), "card").any { it["payment_id"] == declined })

        answer(outcomes(mapOf("run_id" to "rcr_card", "final" to listOf(old), "breaks" to emptyList<Any>())))
        assertEquals("FINAL", status(old))
        val rerun = records("sbkb", from, clock.instant().plusSeconds(60), "card").single { it["payment_id"] == old }
        assertEquals("FINAL", rerun["status"], "a day run again finds what its first run made final")
        assertTrue(records("sbka", from, clock.instant().plusSeconds(60), "card").isEmpty(), "never another bank's")
        mvc.get("/internal/v1/reconciliation/records") {
            header("X-FacePal-Tenant", "sbkb")
            param("from", from.toString())
            param("to", from.plusSeconds(60).toString())
            param("rail", "cash")
        }.andExpect { status { isBadRequest() } }

        val late = paid()
        jdbc.sql("UPDATE payments SET rail = 'card' WHERE id = :id").param("id", late).update()
        val raised = answer(
            outcomes(mapOf("run_id" to "rcr_card2", "breaks" to listOf(mapOf("payment_id" to late, "kind" to "missing_in_acquirer")))),
        )
        assertTrue((raised["exceptions"] as Map<*, *>)[late] is String, "EX-07 for a card payment never settled")
    }

    @Test
    fun `the export lists a completed refund for the merchant's bank, which sent it`() {
        val from = clock.instant()
        val pay = paid()
        val rf =
            mapper.readTree(
                mvc
                    .post("/internal/v1/refunds") {
                        header("Idempotency-Key", UUID.randomUUID().toString())
                        contentType = MediaType.APPLICATION_JSON
                        content =
                            mapper.writeValueAsString(
                                mapOf(
                                    "payment_id" to pay,
                                    "merchant_id" to "mer_001",
                                    "merchant_tenant_id" to "sbka",
                                    "amount" to "10.00",
                                    "currency" to "ILS",
                                ),
                            )
                    }.andReturn()
                    .response.contentAsString,
            )["id"]
                .asText()
        refunds.drive(rf)
        result(rf, "CREDITED")
        val row = records("sbka", from, clock.instant().plusSeconds(1)).single()
        assertEquals("refund", row["kind"])
        assertEquals(pay, row["payment_id"])
        assertEquals("COMPLETED", row["status"])
        assertEquals("10.00", row["amount"])
        assertTrue(records("sbkb", from, clock.instant().plusSeconds(1)).none { it["kind"] == "refund" })
    }

    @Test
    fun `a matched payment moves to FINAL once, with its audit row and payment final event`() {
        val pay = paid()
        val body = mapOf("run_id" to "rcr_1", "final" to listOf(pay), "breaks" to emptyList<Any>())
        val first = answer(outcomes(body))
        assertEquals(listOf(pay), first["finalised"])
        assertEquals("FINAL", status(pay))
        val transitions =
            jdbc.sql(
                "SELECT to_status FROM payment_transitions WHERE payment_id = :id ORDER BY seq",
            ).param("id", pay).query(String::class.java).list()
        assertEquals("FINAL", transitions.last())
        val events =
            jdbc
                .sql(
                    "SELECT payload FROM outbox WHERE topic = 'facepal.payment.v1' AND aggregate_id = :id AND event_type = 'PAYMENT_FINAL'",
                )
                .param("id", pay)
                .query(String::class.java)
                .list()
        assertEquals(1, events.size)
        assertFalse(events.single().contains("acct_tok"))

        // A rerun of the day sends it again under another key: nothing changes.
        val again = answer(outcomes(body))
        assertEquals(emptyList<Any>(), again["finalised"])
        assertEquals(listOf(pay), again["unchanged"])
        assertEquals(
            transitions.size,
            jdbc.sql("SELECT count(*) FROM payment_transitions WHERE payment_id = :id").param("id", pay).query(Int::class.java).single(),
        )
    }

    @Test
    fun `a break raises EX-07 once with its kind`() {
        val pay = paid()
        val body = mapOf(
            "run_id" to "rcr_2",
            "final" to emptyList<Any>(),
            "breaks" to listOf(mapOf("payment_id" to pay, "kind" to "missing_in_iburaq")),
        )
        val first = answer(outcomes(body))

        @Suppress("UNCHECKED_CAST")
        val ex = (first["exceptions"] as Map<String, String>).getValue(pay)
        assertTrue(ex.startsWith("ex_"))
        val second = answer(outcomes(body))
        assertEquals(first["exceptions"], second["exceptions"], "the same exception, not a second one")
        val row = jdbc.sql("SELECT type, status, reason FROM exceptions WHERE payment_id = :id").param("id", pay).query { rs, _ ->
            listOf(rs.getString(1), rs.getString(2), rs.getString(3))
        }.single()
        assertEquals(listOf("EX-07", "OPEN", "missing_in_iburaq"), row)
        assertEquals("CREDITED", status(pay), "a break does not finalise")
    }

    @Test
    fun `another bank's payments are refused, not touched, and the request is checked`() {
        val pay = paid()
        val res = answer(
            outcomes(
                mapOf(
                    "run_id" to "rcr_3",
                    "final" to listOf(pay),
                    "breaks" to listOf(mapOf("payment_id" to pay, "kind" to "amount_differs")),
                ),
                tenant = "sbka",
            ),
        )
        assertEquals(listOf(pay), res["refused"])
        assertEquals("CREDITED", status(pay))
        assertEquals(0, jdbc.sql("SELECT count(*) FROM exceptions WHERE payment_id = :id").param("id", pay).query(Int::class.java).single())

        outcomes(
            mapOf("run_id" to "rcr_3", "final" to emptyList<Any>(), "breaks" to listOf(mapOf("payment_id" to pay, "kind" to "lost"))),
        ).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        outcomes(
            mapOf(
                "run_id" to "rcr_3",
                "final" to List(1001) {
                    "pay_$it"
                },
                "breaks" to emptyList<Any>(),
            ),
        ).andExpect { status { isBadRequest() } }
        mvc.post("/internal/v1/reconciliation/outcomes") {
            header("X-FacePal-Tenant", "sbkb")
            contentType = MediaType.APPLICATION_JSON
            content = """{"run_id":"rcr_3","final":[],"breaks":[]}"""
        }.andExpect { status { isBadRequest() } }
        mvc.get("/internal/v1/reconciliation/records") {
            header("X-FacePal-Tenant", "sbkb")
            param("from", "2026-12-10T00:00:00Z")
            param("to", "2026-12-01T00:00:00Z")
        }.andExpect { status { isBadRequest() } }
    }
}
