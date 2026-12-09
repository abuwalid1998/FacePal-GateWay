package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.FieldCipher
import example.facepal.crypto.VaultTransit
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.SimBankConnector
import example.facepal.transactionengine.payments.CreditorDirectory
import example.facepal.transactionengine.payments.EngineTimings
import example.facepal.transactionengine.payments.FileCreditorDirectory
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.payments.Worker
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("transaction-engine")
data class EngineProperties(
    val merchantsFile: String = "/etc/facepal/merchants.yaml",
    val tenantsDir: String = "/etc/facepal/tenants",
    val bankUrl: String = "http://bank-sim:8091",
    val bankTimeout: Duration = Duration.ofSeconds(5),
    val callbackUrl: String = "http://transaction-engine:8080/internal/v1/bank-results",
    val transit: Transit = Transit(),
) {
    data class Transit(
        val address: String = "http://vault.vault:8200",
        val tokenFile: String = "/vault/secrets/token",
        val key: String = "transaction-engine",
    )
}

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(EngineProperties::class)
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun creditors(p: EngineProperties): CreditorDirectory = FileCreditorDirectory(p.merchantsFile, p.tenantsDir)

    @Bean
    @ConditionalOnMissingBean
    fun fieldCipher(p: EngineProperties): FieldCipher = VaultTransit(p.transit.address, p.transit.tokenFile, p.transit.key)

    @Bean
    @ConditionalOnMissingBean
    fun bankConnector(p: EngineProperties, builder: RestClient.Builder): BankConnector {
        val factory =
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(Duration.ofMillis(500))
                setReadTimeout(p.bankTimeout)
            }
        return SimBankConnector(builder.clone().baseUrl(p.bankUrl).requestFactory(factory).build())
    }

    @Bean
    @ConditionalOnMissingBean
    fun engineTimings(): EngineTimings = EngineTimings()

    @Bean
    fun payments(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        bank: BankConnector,
        creditors: CreditorDirectory,
        cipher: FieldCipher,
        mapper: ObjectMapper,
        clock: Clock,
        p: EngineProperties,
        timings: EngineTimings,
    ) = Payments(jdbc, tx, outbox, idempotency, bank, creditors, cipher, mapper, clock, p.callbackUrl, timings)

    @Bean
    @ConditionalOnProperty("transaction-engine.worker.enabled", havingValue = "true", matchIfMissing = true)
    fun worker(payments: Payments) = Worker(payments)
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
