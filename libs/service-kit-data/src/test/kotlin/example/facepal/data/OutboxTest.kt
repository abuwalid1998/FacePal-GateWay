package example.facepal.data

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.ImportAutoConfiguration
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate

@SpringBootTest(classes = [OutboxTest.Config::class], properties = ["spring.flyway.locations=classpath:db/test-migration"])
class OutboxTest(@Autowired val outbox: Outbox, @Autowired val jdbc: JdbcClient, @Autowired val tx: TransactionTemplate) {
    @Configuration
    @ImportAutoConfiguration(
        DataSourceAutoConfiguration::class,
        DataSourceTransactionManagerAutoConfiguration::class,
        JdbcTemplateAutoConfiguration::class,
        JdbcClientAutoConfiguration::class,
        FlywayAutoConfiguration::class,
        TransactionAutoConfiguration::class,
        DataKitAutoConfiguration::class,
    )
    class Config

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun db(r: DynamicPropertyRegistry) = LocalPostgres.register(r, "outbox_test")
    }

    private val event = OutboxEvent("facepal.payment.v1", "sbka", "pay_1", "PAYMENT_CREATED", """{"a":1}""")

    @BeforeEach
    fun clean() {
        jdbc.sql("DELETE FROM outbox").update()
    }

    @Test
    fun `refuses to write outside a transaction`() {
        assertThatThrownBy { outbox.write(event) }.isInstanceOf(OutsideTransaction::class.java)
    }

    @Test
    fun `event commits with the state change`() {
        tx.executeWithoutResult { outbox.write(event) }
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long::class.java).single()).isEqualTo(1)
    }

    @Test
    fun `event is rolled back with the state change`() {
        runCatching {
            tx.executeWithoutResult {
                outbox.write(event)
                error("business rule failed")
            }
        }
        assertThat(jdbc.sql("SELECT count(*) FROM outbox").query(Long::class.java).single()).isZero()
    }

    @Test
    fun `refuses a topic that is not a FacePal event family`() {
        assertThatThrownBy { tx.executeWithoutResult { outbox.write(event.copy(topic = "random")) } }
            .isInstanceOf(IllegalArgumentException::class.java)
    }
}
