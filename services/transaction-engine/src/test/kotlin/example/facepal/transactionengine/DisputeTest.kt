package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.Payments
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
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
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Customer disputes (BRD EX-08, ADR-0063): an EX-08 a person opens on a payment, closed with an outcome. */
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
class DisputeTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val jdbc: JdbcClient,
    @Autowired val payments: Payments,
    @Autowired val bank: ScriptedBank,
    @Autowired val clock: TestClock,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_dispute_test")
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

    private fun sent(): String {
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
                "amount" to "40.00",
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        payments.drive(pay)
        return pay
    }

    private fun bankResult(pay: String, status: String, reason: String) = mvc.post("/internal/v1/bank-results") {
        header("Idempotency-Key", "br-$pay")
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(mapOf("payment_id" to pay, "status" to status, "reason_code" to reason))
    }.andExpect { status { isNoContent() } }

    private fun credited(): String = sent().also { bankResult(it, "CREDITED", "ACSC") }

    private fun open(
        pay: String,
        body: Map<String, Any?> = mapOf("kind" to "unauthorised", "channel" to "call_centre", "note" to "customer did not make it"),
        key: String = UUID.randomUUID().toString(),
        tenant: String = "sbkb",
        actor: String? = "u_ops_1",
    ): ResultActionsDsl = mvc.post("/internal/gateway/v1/payments/$pay/disputes") {
        header("X-FacePal-Tenant", tenant)
        header("Idempotency-Key", key)
        actor?.let {
            header("X-FacePal-Actor-Sub", it)
            header("X-FacePal-Actor-Base", "OPS")
        }
        contentType = MediaType.APPLICATION_JSON
        content = mapper.writeValueAsString(body)
    }

    private fun update(ex: String, body: Map<String, Any?>, key: String = UUID.randomUUID().toString()): ResultActionsDsl =
        mvc.patch("/internal/gateway/v1/exceptions/$ex") {
            header("X-FacePal-Tenant", "sbkb")
            header("Idempotency-Key", key)
            header("X-FacePal-Actor-Sub", "u_sup_1")
            header("X-FacePal-Actor-Base", "SUP")
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }

    private fun json(r: ResultActionsDsl): Map<String, Any?> = mapper.readValue(r.andReturn().response.contentAsString)

    private fun code(r: ResultActionsDsl): String? = json(r)["code"] as String?

    private fun events(pay: String): List<Map<String, Any?>> = jdbc
        .sql("SELECT payload FROM outbox WHERE topic = 'facepal.exception.v1' AND aggregate_id = :id ORDER BY created_at, id")
        .param("id", pay)
        .query(String::class.java)
        .list()
        .map { mapper.readValue(it) }

    @Suppress("UNCHECKED_CAST")
    private fun dispute(item: Map<String, Any?>): Map<String, Any?> = item["dispute"] as Map<String, Any?>

    @Test
    fun `EX-08 a dispute opens an EX-08 on a credited payment, names who opened it and publishes its kind`() {
        val pay = credited()
        val ex = json(open(pay).andExpect { status { isCreated() } })
        assertEquals("EX-08", ex["type"])
        assertEquals("OPEN", ex["status"])
        assertEquals(pay, ex["payment_id"])
        assertEquals(mapOf("kind" to "unauthorised", "channel" to "call_centre"), dispute(ex))
        val raised = Instant.parse(ex["raised_at"] as String)
        assertEquals(raised + Duration.ofDays(3), Instant.parse(ex["due_at"] as String), "EX-08 is resolved within 3 days")
        @Suppress("UNCHECKED_CAST")
        val first = (ex["history"] as List<Map<String, Any?>>).single()
        assertEquals("u_ops_1", first["actor"])
        assertEquals("customer did not make it", first["reason"])
        val event = events(pay).single { it["type"] == "EXCEPTION_RAISED" && it["exception_type"] == "EX-08" }
        assertEquals("unauthorised", event["dispute_kind"])
        assertNull(event["dispute_outcome"])
        assertTrue("customer did not make it" !in mapper.writeValueAsString(event), "the note never leaves the engine")
    }

    @Test
    fun `EX-08 the same key answers the same dispute, and a payment has one dispute only`() {
        val pay = credited()
        val key = UUID.randomUUID().toString()
        val first = json(open(pay, key = key).andExpect { status { isCreated() } })
        val again = json(open(pay, key = key).andExpect { status { isCreated() } })
        assertEquals(first["id"], again["id"])
        assertEquals(1, events(pay).count { it["exception_type"] == "EX-08" }, "a replay publishes nothing")
        assertEquals("DISPUTE_EXISTS", code(open(pay).andExpect { status { isConflict() } }))
        update(first["id"] as String, mapOf("status" to "RESOLVED", "outcome" to "withdrawn", "reason" to "customer withdrew"))
            .andExpect { status { isOk() } }
        assertEquals("DISPUTE_EXISTS", code(open(pay).andExpect { status { isConflict() } }), "a closed dispute is not opened again")
    }

    @Test
    fun `EX-08 only a payment that took the customer's money can be disputed, and only by its bank`() {
        assertEquals("PAYMENT_NOT_DISPUTABLE", code(open(sent()).andExpect { status { isConflict() } }), "still in flight")
        val rejected = sent().also { bankResult(it, "REJECTED", "AM04") }
        assertEquals("PAYMENT_NOT_DISPUTABLE", code(open(rejected).andExpect { status { isConflict() } }))
        val pay = credited()
        open(pay, tenant = "sbka").andExpect { status { isNotFound() } }
        open("pay_nothing").andExpect { status { isNotFound() } }
        open(pay, actor = null).andExpect { status { isForbidden() } }
    }

    @Test
    fun `EX-08 the body follows the contract, and a scheme reference goes only with a card payment`() {
        val pay = credited()
        val ok = mapOf("kind" to "other", "channel" to "branch", "note" to "n")
        open(pay, ok - "note").andExpect { status { isBadRequest() } }
        open(pay, ok + ("note" to "")).andExpect { status { isBadRequest() } }
        open(pay, ok + ("note" to "x".repeat(501))).andExpect { status { isBadRequest() } }
        open(pay, ok + ("kind" to "angry")).andExpect { status { isBadRequest() } }
        open(pay, ok + ("channel" to "pigeon")).andExpect { status { isBadRequest() } }
        open(pay, ok + ("iban" to "PS92PALS000000000400123456702")).andExpect { status { isBadRequest() } }
        open(pay, ok + ("scheme_reference" to "4111 1111 1111 1111")).andExpect { status { isBadRequest() } }
        assertEquals(
            "SCHEME_REFERENCE_NOT_CARD",
            code(open(pay, ok + ("scheme_reference" to "CB-1")).andExpect { status { isBadRequest() } }),
        )
        jdbc.sql("UPDATE payments SET rail = 'card' WHERE id = :id").param("id", pay).update()
        val ex = json(open(pay, ok + ("scheme_reference" to "CB-2026-0042")).andExpect { status { isCreated() } })
        assertEquals("CB-2026-0042", dispute(ex)["scheme_reference"])
    }

    @Test
    fun `EX-08 resolving a dispute needs an outcome, which closes it and is published, and other types refuse one`() {
        val pay = credited()
        val ex = json(open(pay).andExpect { status { isCreated() } })["id"] as String
        assertEquals(
            "OUTCOME_REQUIRED",
            code(
                update(ex, mapOf("status" to "RESOLVED", "reason" to "done")).andExpect {
                    status { isBadRequest() }
                },
            ),
        )
        update(ex, mapOf("status" to "IN_PROGRESS", "outcome" to "refunded", "reason" to "x")).andExpect { status { isBadRequest() } }
        update(ex, mapOf("status" to "RESOLVED", "outcome" to "won", "reason" to "x")).andExpect { status { isBadRequest() } }
        clock.advance(Duration.ofHours(2))
        val closed = json(
            update(ex, mapOf("status" to "RESOLVED", "outcome" to "refunded", "reason" to "merchant refunded")).andExpect {
                status { isOk() }
            },
        )
        assertEquals("RESOLVED", closed["status"])
        assertEquals("refunded", dispute(closed)["outcome"])
        assertEquals(clock.instant().toString(), dispute(closed)["closed_at"])
        val event = events(pay).last()
        assertEquals("EXCEPTION_UPDATED", event["type"])
        assertEquals("unauthorised", event["dispute_kind"])
        assertEquals("refunded", event["dispute_outcome"])

        val other = sent().also { bankResult(it, "REJECTED", "AM04") }
        val ex3 = mapper.readValue<Map<String, Any?>>(
            mvc.get("/internal/gateway/v1/exceptions?payment_id=$other") { header("X-FacePal-Tenant", "sbkb") }
                .andReturn().response.contentAsString,
        ).let {
            @Suppress("UNCHECKED_CAST")
            (it["items"] as List<Map<String, Any?>>).single()["id"]
                as String
        }
        update(ex3, mapOf("status" to "RESOLVED", "outcome" to "refunded", "reason" to "x")).andExpect { status { isBadRequest() } }
        val plain = json(update(ex3, mapOf("status" to "RESOLVED", "reason" to "customer paid again")).andExpect { status { isOk() } })
        assertNull(plain["dispute"])
        assertNull(events(other).last()["dispute_kind"])
    }

    @Test
    fun `RP-29 complaints and disputes per kind, channel and outcome, with the time to close`() {
        val start = clock.instant()
        val a = json(open(credited(), mapOf("kind" to "goods_not_received", "channel" to "bank_app", "note" to "a")))["id"] as String
        val b = json(open(credited(), mapOf("kind" to "goods_not_received", "channel" to "bank_app", "note" to "b")))["id"] as String
        open(credited(), mapOf("kind" to "goods_not_received", "channel" to "bank_app", "note" to "c")).andExpect { status { isCreated() } }
        clock.advance(Duration.ofHours(5))
        update(a, mapOf("status" to "RESOLVED", "outcome" to "refunded", "reason" to "r")).andExpect { status { isOk() } }
        clock.advance(Duration.ofDays(4))
        update(b, mapOf("status" to "RESOLVED", "outcome" to "not_upheld", "reason" to "r")).andExpect { status { isOk() } }

        val day = start.atZone(ZoneOffset.UTC).toLocalDate()
        val body: Map<String, Any?> = mapper.readValue(
            mvc.get("/internal/gateway/v1/reports/RP-29?from=${day.minusDays(1)}&to=${day.plusDays(1)}&time_zone=UTC") {
                header("X-FacePal-Tenant", "sbkb")
            }.andExpect { status { isOk() } }.andReturn().response.contentAsString,
        )
        assertEquals(
            listOf("kind", "channel", "outcome", "disputes", "closed", "closed_in_time", "median_hours_to_close"),
            body["columns"],
        )
        @Suppress("UNCHECKED_CAST")
        val rows = (body["rows"] as List<List<String?>>).filter { it[0] == "goods_not_received" && it[1] == "bank_app" }
        assertEquals(
            listOf(
                listOf("goods_not_received", "bank_app", "not_upheld", "1", "1", "0", "101"),
                listOf("goods_not_received", "bank_app", "open", "1", "0", "0", null),
                listOf("goods_not_received", "bank_app", "refunded", "1", "1", "1", "5"),
            ),
            rows,
        )
        assertTrue(mapper.writeValueAsString(body).let { "pay_" !in it && "ex_" !in it }, "counts only")
    }
}
