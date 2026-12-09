package example.facepal.data

import example.facepal.common.IdempotencyConflict
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@SpringBootTest(classes = [OutboxTest.Config::class], properties = ["spring.flyway.locations=classpath:db/test-migration"])
class IdempotentResponsesTest(@Autowired val idem: IdempotentResponses, @Autowired val jdbc: JdbcClient, @Autowired val outbox: Outbox) {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun db(r: DynamicPropertyRegistry) = LocalPostgres.register(r, "idempotency_test")
    }

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM idempotency_keys").update()
        jdbc.sql("DELETE FROM outbox").update()
    }

    private val event = OutboxEvent("facepal.payment.v1", "sbka", "pay_1", "PAYMENT_CREATED", "{}")

    @Test
    fun `a repeat returns the first answer without doing the work again`() {
        val runs = AtomicInteger()
        val first = idem.execute("create", "k1", "sbka", "fp") { StoredResponse(201, """{"n":${runs.incrementAndGet()}}""") }
        val again = idem.execute("create", "k1", "sbka", "fp") { StoredResponse(201, """{"n":${runs.incrementAndGet()}}""") }
        assertThat(again).isEqualTo(first)
        assertThat(runs.get()).isEqualTo(1)
    }

    @Test
    fun `a refusal is remembered too`() {
        idem.execute("approve", "k2", "sbka", "fp") { StoredResponse(403, """{"code":"SIGNATURE_INVALID"}""") }
        assertThat(idem.execute("approve", "k2", "sbka", "fp") { StoredResponse(202, "{}") }.status).isEqualTo(403)
    }

    @Test
    fun `the same key with another request or another tenant is a conflict`() {
        idem.execute("create", "k3", "sbka", "fp") { StoredResponse(201, "{}") }
        assertThatThrownBy {
            idem.execute("create", "k3", "sbka", "other") { StoredResponse(201, "{}") }
        }.isInstanceOf(IdempotencyConflict::class.java)
        assertThatThrownBy {
            idem.execute("create", "k3", "sbkb", "fp") { StoredResponse(201, "{}") }
        }.isInstanceOf(IdempotencyConflict::class.java)
    }

    @Test
    fun `work that fails leaves nothing behind, so a retry runs it`() {
        assertThatThrownBy {
            idem.execute("create", "k4", "sbka", "fp") {
                outbox.write(event)
                error("bank down")
            }
        }.hasMessage("bank down")
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long::class.java).single()).isZero()
        assertThat(idem.execute("create", "k4", "sbka", "fp") { StoredResponse(201, "ok") }.body).isEqualTo("ok")
    }

    @Test
    fun `the work's own writes commit with the answer`() {
        idem.execute("create", "k5", "sbka", "fp") {
            outbox.write(event)
            StoredResponse(201, "{}")
        }
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long::class.java).single()).isEqualTo(1)
    }

    @Test
    fun `concurrent calls with one key do the work once`() {
        val runs = AtomicInteger()
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(8)
        val answers =
            (1..8).map {
                pool.submit<StoredResponse> {
                    start.await()
                    idem.execute("create", "k6", "sbka", "fp") {
                        Thread.sleep(50)
                        StoredResponse(201, "run ${runs.incrementAndGet()}")
                    }
                }
            }
        start.countDown()
        val bodies = answers.map { it.get(10, TimeUnit.SECONDS).body }.toSet()
        pool.shutdown()
        assertThat(runs.get()).isEqualTo(1)
        assertThat(bodies).containsExactly("run 1")
    }
}
