package example.facepal.data

import org.assertj.core.api.Assertions.assertThat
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
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

@SpringBootTest(classes = [HousekeepingTest.Config::class], properties = ["spring.flyway.locations=classpath:db/test-migration"])
class HousekeepingTest(@Autowired val jdbc: JdbcClient) {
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
        fun db(r: DynamicPropertyRegistry) = LocalPostgres.register(r, "housekeeping_test")
    }

    private val now = Instant.parse("2026-12-22T10:00:00Z")

    private fun put(id: String, age: Duration) {
        val at = Timestamp.from(now.minus(age))
        jdbc
            .sql(
                "INSERT INTO outbox (id, topic, tenant_id, aggregate_id, event_type, payload, created_at) " +
                    "VALUES (:id, 'facepal.payment.v1', 'sbka', 'pay_1', 'PAYMENT_CREATED', '{}', :at)",
            ).param("id", id)
            .param("at", at)
            .update()
        jdbc
            .sql(
                "INSERT INTO idempotency_keys (scope, idem_key, tenant_id, fingerprint, created_at) VALUES ('s', :id, 'sbka', 'f', :at)",
            ).param("id", id)
            .param("at", at)
            .update()
    }

    private fun ids(sql: String) = jdbc.sql(sql).query(String::class.java).list()

    @Test
    fun `events are kept for a week and answers for two days`() {
        jdbc.sql("DELETE FROM outbox").update()
        jdbc.sql("DELETE FROM idempotency_keys").update()
        put("new", Duration.ofHours(1))
        put("a day old", Duration.ofHours(25))
        put("three days old", Duration.ofDays(3))
        repeat(1001) { put("old$it", Duration.ofDays(8)) }

        Housekeeping(jdbc, Clock.fixed(now, ZoneOffset.UTC)).use { it.sweep() }

        assertThat(ids("SELECT id FROM outbox ORDER BY id")).containsExactly("a day old", "new", "three days old")
        assertThat(ids("SELECT idem_key FROM idempotency_keys ORDER BY idem_key")).containsExactly("a day old", "new")
    }
}
