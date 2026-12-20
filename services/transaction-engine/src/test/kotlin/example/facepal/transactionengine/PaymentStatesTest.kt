package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Ids
import example.facepal.crypto.LocalVault
import example.facepal.data.LocalPostgres
import example.facepal.transactionengine.payments.PaymentStates
import io.micrometer.core.instrument.MeterRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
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
import java.io.File
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID

/**
 * The engine publishes how many payments are in each in-flight state and how long the oldest
 * unknown one has been unknown (stage W): the chaos experiments' probes and the
 * dashboards read them to show that every payment ends once after a failure (design 4.12).
 */
@SpringBootTest(
    properties = [
        "management.server.port=",
        "management.tracing.enabled=false",
        "transaction-engine.worker.enabled=false",
        "transaction-engine.bank-mode=sim",
    ],
)
@AutoConfigureMockMvc
@AutoConfigureObservability(tracing = false)
@Import(EngineTest.Fakes::class)
class PaymentStatesTest(
    @Autowired val mvc: MockMvc,
    @Autowired val mapper: ObjectMapper,
    @Autowired val clock: TestClock,
    @Autowired val jdbc: JdbcClient,
    @Autowired val states: PaymentStates,
    @Autowired val meters: MeterRegistry,
) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun props(registry: DynamicPropertyRegistry) {
            LocalPostgres.register(registry, "transaction_engine_payment_states_test")
            val vault = LocalVault.transitKey("transaction-engine")
            registry.add("transaction-engine.transit.address") { vault.address }
            registry.add("transaction-engine.transit.token-file") { vault.tokenFile }
            val root = System.getProperty("facepal.root")
            registry.add("transaction-engine.tenants-dir") { File(root, "tenants").path }
            registry.add("transaction-engine.merchants-file") { File(root, "sim/seed/data/merchants.yaml").path }
        }
    }

    private fun start(): String {
        clock.advance(Duration.ofSeconds(1))
        val pay = Ids.new("pay", clock.instant())
        val body =
            mapOf(
                "payment_id" to pay,
                "request_id" to Ids.withPrefix(pay, "rq"),
                "payer_tenant_id" to "sbkb",
                "merchant_tenant_id" to "sbka",
                "merchant_id" to "mer_001",
                "terminal_id" to "term_001_01",
                "amount" to "12.30",
                "currency" to "ILS",
                "source_account_ref" to "acct_tok_" + UUID.randomUUID().toString().take(8),
                "step_up_confirmed" to false,
            )
        mvc.post("/internal/v1/payments") {
            header("Idempotency-Key", body["request_id"] as String)
            contentType = MediaType.APPLICATION_JSON
            content = mapper.writeValueAsString(body)
        }.andExpect { status { isAccepted() } }
        return pay
    }

    private fun transition(id: String, from: String, to: String, secondsAgo: Long) = jdbc
        .sql(
            """
            INSERT INTO payment_transitions (id, payment_id, seq, tenant_id, from_status, to_status, at)
            VALUES (:tid, :id, (SELECT max(seq) + 1 FROM payment_transitions WHERE payment_id = :id), 'sbkb', :from, :to, :at)
            """.trimIndent(),
        ).param("tid", Ids.new("ptr", clock.instant()))
        .param("id", id)
        .param("from", from)
        .param("to", to)
        .param("at", Timestamp.from(clock.instant().minusSeconds(secondsAgo)))
        .update()

    private fun gauge(state: String): Double? = meters.find("facepal_payments_in_state").tag("state", state).gauge()?.value()

    @Test
    fun `SD-4-12 unknown status, every in-flight state is counted and the oldest unknown payment's wait is published`() {
        val first = start()
        start()
        start()
        // A payment the bank never answered: sent 100 s ago, UNKNOWN for the last 90 s.
        jdbc
            .sql("UPDATE payments SET status = 'UNKNOWN', sent_at = :sent WHERE id = :id")
            .param("sent", Timestamp.from(clock.instant().minusSeconds(100)))
            .param("id", first)
            .update()
        transition(first, "SUBMITTED", "SENT", 100)
        transition(first, "SENT", "UNKNOWN", 90)

        states.refresh()

        assertThat(gauge("AUTHORISED")).isEqualTo(2.0)
        assertThat(gauge("UNKNOWN")).isEqualTo(1.0)
        // Every in-flight state is published, at zero when empty, so "== 0" checks never see no data.
        for (s in listOf("CREATED", "HELD", "SUBMITTED", "SENT")) assertThat(gauge(s)).isEqualTo(0.0)
        // Terminal states grow without end and say nothing about stuck money: not published.
        assertThat(meters.find("facepal_payments_in_state").tag("state", "CREDITED").gauge()).isNull()
        assertThat(meters.find("facepal_payments_oldest_unknown_seconds").gauge()?.value()).isEqualTo(90.0)

        val text = mvc.get("/actuator/prometheus").andReturn().response.contentAsString
        assertThat(text).contains("facepal_payments_in_state{application=\"transaction-engine\",state=\"UNKNOWN\"} 1.0")
        assertThat(text).contains("facepal_payments_oldest_unknown_seconds{application=\"transaction-engine\"} 90.0")
        // The p95 alert rules read request histograms; service-kit turns them on (MetricsDefaults).
        assertThat(text).contains("http_server_requests_seconds_bucket{application=\"transaction-engine\"")
    }

    @Test
    fun `SD-4-12 unknown status, the oldest unknown wait is zero when none is unknown`() {
        jdbc.sql("UPDATE payments SET status = 'CREDITED' WHERE status = 'UNKNOWN'").update()
        states.refresh()
        assertThat(gauge("UNKNOWN")).isEqualTo(0.0)
        assertThat(meters.find("facepal_payments_oldest_unknown_seconds").gauge()?.value()).isEqualTo(0.0)
    }

    private fun integration(bank: String, service: String, state: String) = jdbc
        .sql(
            """
            INSERT INTO integration_status (tenant_id, service, state, since, error_rate, answers, checked_at)
            VALUES (:t, :s, :st, :at, '0.0000', 0, :at)
            ON CONFLICT (tenant_id, service) DO UPDATE SET state = :st
            """.trimIndent(),
        ).param("t", bank)
        .param("s", service)
        .param("st", state)
        .param("at", Timestamp.from(clock.instant()))
        .update()

    private fun integrations(service: String, state: String): Double? =
        meters.find("facepal_integrations_in_state").tag("service", service).tag("state", state).gauge()?.value()

    @Test
    fun `IN-01 the number of banks whose connector or iBURAQ is down or degraded is published for alerting, without naming a bank`() {
        jdbc.sql("DELETE FROM integration_status").update()
        integration("sbka", "connector", "DOWN")
        integration("sbkb", "connector", "OPERATIONAL")
        integration("sbka", "iburaq", "DEGRADED")
        integration("sbkb", "iburaq", "DEGRADED")

        states.refresh()

        assertThat(integrations("connector", "DOWN")).isEqualTo(1.0)
        assertThat(integrations("connector", "DEGRADED")).isEqualTo(0.0)
        assertThat(integrations("iburaq", "DEGRADED")).isEqualTo(2.0)
        assertThat(integrations("iburaq", "DOWN")).isEqualTo(0.0)
        // Operational is the absence of trouble: not published. No bank is named in a label.
        assertThat(meters.find("facepal_integrations_in_state").tag("state", "OPERATIONAL").gauge()).isNull()
        val text = mvc.get("/actuator/prometheus").andReturn().response.contentAsString
        val down = "facepal_integrations_in_state{application=\"transaction-engine\",service=\"connector\",state=\"DOWN\"}"
        assertThat(text).contains("$down 1.0")
        assertThat(text.lines().filter { it.startsWith("facepal_integrations_in_state") }).noneMatch { it.contains("sbk") }
    }
}
