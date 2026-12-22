package example.facepal.data

import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.JdbcClientAutoConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

@AutoConfiguration(after = [JdbcClientAutoConfiguration::class, DataSourceTransactionManagerAutoConfiguration::class])
class DataKitAutoConfiguration {
    @Bean
    @ConditionalOnBean(JdbcClient::class)
    @ConditionalOnMissingBean
    fun outbox(jdbc: JdbcClient) = Outbox(jdbc)

    @Bean
    @ConditionalOnBean(JdbcClient::class, PlatformTransactionManager::class)
    @ConditionalOnMissingBean
    fun idempotentResponses(jdbc: JdbcClient, txm: PlatformTransactionManager) = IdempotentResponses(jdbc, TransactionTemplate(txm))

    @Bean
    @ConditionalOnBean(JdbcClient::class, PlatformTransactionManager::class)
    @ConditionalOnMissingBean
    fun serviceCalendars(jdbc: JdbcClient, idempotency: IdempotentResponses) = ServiceCalendars(jdbc, idempotency)

    @Bean(destroyMethod = "close")
    @ConditionalOnBean(JdbcClient::class)
    @ConditionalOnMissingBean
    fun housekeeping(jdbc: JdbcClient) = Housekeeping(jdbc).start()
}
