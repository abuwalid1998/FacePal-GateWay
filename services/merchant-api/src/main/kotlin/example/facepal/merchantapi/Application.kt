package example.facepal.merchantapi

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.kit.workload.WorkloadTls
import example.facepal.merchantapi.dashboard.MerchantDirectory
import example.facepal.merchantapi.downstream.EngineService
import example.facepal.merchantapi.downstream.HttpEngineService
import example.facepal.merchantapi.downstream.HttpPaymentRequestService
import example.facepal.merchantapi.downstream.PaymentRequestService
import example.facepal.merchantapi.payments.MerchantPayments
import example.facepal.merchantapi.payments.Signals
import example.facepal.merchantapi.registry.Registry
import example.facepal.merchantapi.webhooks.HttpNotificationService
import example.facepal.merchantapi.webhooks.NotificationService
import example.facepal.merchantapi.webhooks.Webhooks
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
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
    /** The notification service (stage N, ADR-0018): it holds webhook endpoints and secrets, and delivers. */
    val notificationsUrl: String = "http://notifications:8080",
    val timeout: Duration = Duration.ofSeconds(5),
    val webhooks: Webhooks = Webhooks(),
) {
    data class Webhooks(
        /** Local runs only: http URLs (a receiver on localhost). The notification service checks addresses. */
        val allowLocal: Boolean = false,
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
    fun notificationService(
        p: MerchantApiProperties,
        builder: RestClient.Builder,
        mapper: ObjectMapper,
        tls: WorkloadTls,
    ): NotificationService = HttpNotificationService(client(builder, tls, "notifications", p.notificationsUrl, p.timeout), mapper)

    @Bean
    fun registry(jdbc: JdbcClient, tx: TransactionTemplate, notifications: NotificationService, clock: Clock, p: MerchantApiProperties) =
        Registry(jdbc, tx, notifications, clock, p.tenantsDir, p.webhooks.allowLocal)

    @Bean
    fun seedRegistry(registry: Registry, p: MerchantApiProperties) =
        ApplicationRunner { p.seedMerchantsFile?.takeIf { it.isNotBlank() }?.let(registry::seed) }

    @Bean
    @ConditionalOnMissingBean
    fun paymentRequestService(p: MerchantApiProperties, builder: RestClient.Builder, tls: WorkloadTls): PaymentRequestService =
        HttpPaymentRequestService(client(builder, tls, "payment-request", p.paymentRequestUrl, p.timeout))

    @Bean
    @ConditionalOnMissingBean
    fun engineService(p: MerchantApiProperties, builder: RestClient.Builder, tls: WorkloadTls): EngineService =
        HttpEngineService(client(builder, tls, "transaction-engine", p.transactionEngineUrl, p.timeout))

    @Bean
    fun webhooks(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        registry: Registry,
        notifications: NotificationService,
        mapper: ObjectMapper,
        clock: Clock,
    ) = Webhooks(jdbc, tx, registry, notifications, mapper, clock)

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

    /** The bank dashboard's Merchants module (ADR-0044), through gateway-api. */
    @Bean
    fun merchantDirectory(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        idempotency: IdempotentResponses,
        registry: Registry,
        payments: MerchantPayments,
        mapper: ObjectMapper,
        clock: Clock,
    ) = MerchantDirectory(jdbc, tx, idempotency, registry, payments, mapper, clock)

    @Bean
    @ConditionalOnProperty("merchant-api.worker.enabled", havingValue = "true", matchIfMissing = true)
    fun worker(webhooks: Webhooks, payments: MerchantPayments) = Worker(webhooks, payments)

    private fun client(builder: RestClient.Builder, tls: WorkloadTls, service: String, url: String, timeout: Duration): RestClient {
        val factory = tls.requestFactory(service, Duration.ofMillis(500), timeout)
        return builder.clone().baseUrl(url).requestFactory(factory).build()
    }
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
