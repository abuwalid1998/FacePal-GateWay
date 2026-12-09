package example.facepal.merchantapi

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.FieldCipher
import example.facepal.crypto.VaultTransit
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.merchantapi.downstream.EngineService
import example.facepal.merchantapi.downstream.HttpEngineService
import example.facepal.merchantapi.downstream.HttpPaymentRequestService
import example.facepal.merchantapi.downstream.PaymentRequestService
import example.facepal.merchantapi.payments.MerchantPayments
import example.facepal.merchantapi.payments.Signals
import example.facepal.merchantapi.registry.Registry
import example.facepal.merchantapi.webhooks.HttpWebhookSender
import example.facepal.merchantapi.webhooks.WebhookSender
import example.facepal.merchantapi.webhooks.Webhooks
import org.springframework.boot.ApplicationRunner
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

@ConfigurationProperties("merchant-api")
data class MerchantApiProperties(
    val tenantsDir: String = "/etc/facepal/tenants",
    /** Sandbox: merchants and terminals loaded at start (sim/seed/data/merchants.yaml). */
    val seedMerchantsFile: String? = null,
    val paymentRequestUrl: String = "http://payment-request:8080",
    val transactionEngineUrl: String = "http://transaction-engine:8080",
    val timeout: Duration = Duration.ofSeconds(5),
    val webhooks: Webhooks = Webhooks(),
    val transit: Transit = Transit(),
) {
    data class Webhooks(
        val timeout: Duration = Duration.ofSeconds(10),
        /** Local runs only: http URLs and private addresses (a receiver on localhost). */
        val allowLocal: Boolean = false,
    )

    data class Transit(
        val address: String = "http://vault.vault:8200",
        val tokenFile: String = "/vault/secrets/token",
        val key: String = "merchant-api",
    )
}

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(MerchantApiProperties::class)
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun fieldCipher(p: MerchantApiProperties): FieldCipher = VaultTransit(p.transit.address, p.transit.tokenFile, p.transit.key)

    @Bean
    fun registry(jdbc: JdbcClient, tx: TransactionTemplate, cipher: FieldCipher, clock: Clock, p: MerchantApiProperties) =
        Registry(jdbc, tx, cipher, clock, p.tenantsDir, p.webhooks.allowLocal)

    @Bean
    fun seedRegistry(registry: Registry, p: MerchantApiProperties) =
        ApplicationRunner { p.seedMerchantsFile?.takeIf { it.isNotBlank() }?.let(registry::seed) }

    @Bean
    @ConditionalOnMissingBean
    fun paymentRequestService(p: MerchantApiProperties, builder: RestClient.Builder): PaymentRequestService =
        HttpPaymentRequestService(client(builder, p.paymentRequestUrl, p.timeout))

    @Bean
    @ConditionalOnMissingBean
    fun engineService(p: MerchantApiProperties, builder: RestClient.Builder): EngineService =
        HttpEngineService(client(builder, p.transactionEngineUrl, p.timeout))

    @Bean
    @ConditionalOnMissingBean
    fun webhookSender(p: MerchantApiProperties): WebhookSender = HttpWebhookSender(p.webhooks.timeout, p.webhooks.allowLocal)

    @Bean
    fun webhooks(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        outbox: Outbox,
        registry: Registry,
        sender: WebhookSender,
        mapper: ObjectMapper,
        clock: Clock,
    ) = Webhooks(jdbc, tx, outbox, registry, sender, mapper, clock)

    @Bean
    fun signals() = Signals()

    @Bean
    fun merchantPayments(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        idempotency: IdempotentResponses,
        registry: Registry,
        webhooks: Webhooks,
        requests: PaymentRequestService,
        engine: EngineService,
        signals: Signals,
        mapper: ObjectMapper,
        clock: Clock,
    ) = MerchantPayments(jdbc, tx, idempotency, registry, webhooks, requests, engine, signals, mapper, clock)

    @Bean
    @ConditionalOnProperty("merchant-api.worker.enabled", havingValue = "true", matchIfMissing = true)
    fun worker(webhooks: Webhooks, payments: MerchantPayments) = Worker(webhooks, payments)

    private fun client(builder: RestClient.Builder, url: String, timeout: Duration): RestClient {
        val factory =
            SimpleClientHttpRequestFactory().apply {
                setConnectTimeout(Duration.ofMillis(500))
                setReadTimeout(timeout)
            }
        return builder.clone().baseUrl(url).requestFactory(factory).build()
    }
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
