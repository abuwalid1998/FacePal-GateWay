package example.facepal.transactionengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.crypto.FieldCipher
import example.facepal.crypto.Pkcs11Config
import example.facepal.crypto.Pkcs11Token
import example.facepal.crypto.VaultTransit
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.kit.workload.WorkloadTls
import example.facepal.transactionengine.bank.BankConnector
import example.facepal.transactionengine.bank.CardRail
import example.facepal.transactionengine.bank.ConnectorBankConnector
import example.facepal.transactionengine.bank.ConnectorDirectory
import example.facepal.transactionengine.bank.InstructionKey
import example.facepal.transactionengine.bank.SimBankConnector
import example.facepal.transactionengine.bank.TokenServiceRail
import example.facepal.transactionengine.billing.Billing
import example.facepal.transactionengine.billing.FeeSchedule
import example.facepal.transactionengine.exceptions.Exceptions
import example.facepal.transactionengine.gateway.ApprovalChecker
import example.facepal.transactionengine.gateway.HttpApprovalChecker
import example.facepal.transactionengine.gateway.MessageTrail
import example.facepal.transactionengine.gateway.PaymentEvidence
import example.facepal.transactionengine.integrations.HealthProbe
import example.facepal.transactionengine.integrations.HttpHealthProbe
import example.facepal.transactionengine.integrations.IntegrationMonitor
import example.facepal.transactionengine.integrations.IntegrationMonitorJob
import example.facepal.transactionengine.integrations.IntegrationSettings
import example.facepal.transactionengine.integrations.StatusNotices
import example.facepal.transactionengine.notify.HttpMerchantEvents
import example.facepal.transactionengine.notify.MerchantEvents
import example.facepal.transactionengine.notify.MerchantNotifications
import example.facepal.transactionengine.payments.CreditorDirectory
import example.facepal.transactionengine.payments.EngineTimings
import example.facepal.transactionengine.payments.FileCreditorDirectory
import example.facepal.transactionengine.payments.PaymentStates
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.payments.Worker
import example.facepal.transactionengine.recalls.Recalls
import example.facepal.transactionengine.refunds.Refunds
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.boot.ssl.SslBundle
import org.springframework.boot.ssl.pem.PemSslStoreBundle
import org.springframework.boot.ssl.pem.PemSslStoreDetails
import org.springframework.context.annotation.Bean
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.net.URI
import java.net.http.HttpClient
import java.nio.file.Path
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("transaction-engine")
data class EngineProperties(
    val merchantsFile: String = "/etc/facepal/merchants.yaml",
    /** FacePal's fee plans (platform/billing/fee-plans.yaml, ADR-0036). */
    val feePlansFile: String = "/etc/facepal/fee-plans.yaml",
    val tenantsDir: String = "/etc/facepal/tenants",
    /** FacePal's status notices for banks (platform/status/notices.yaml, ADR-0056); empty: none. */
    val statusNoticesFile: String = "",
    /** `connector` (signed instructions to each bank's connector, ADR-0019) or `sim` (the bank simulator, tests). */
    val bankMode: String = "connector",
    val bankUrl: String = "http://bank-sim:8091",
    val connectorUrls: String = "",
    /** The bank simulator's health check, for every bank in `sim` mode (ADR-0029). */
    val bankHealthUrl: String = "http://bank-sim:9091/healthz",
    /** Overrides `connector.health_url` per bank: "sbka=https://...,sbkb=https://..." (ADR-0029). */
    val connectorHealthUrls: String = "",
    val connectorTls: ConnectorTls = ConnectorTls(),
    val signing: Signing = Signing(),
    val bankTimeout: Duration = Duration.ofSeconds(5),
    val callbackUrl: String = "http://transaction-engine:8080/internal/v1/bank-results",
    val merchantApiUrl: String = "http://merchant-api:8080",
    /** Checks a kept approval again when someone opens a payment's evidence (ADR-0076). */
    val trustEngineUrl: String = "http://trust-engine:8080",
    /** The token service (stage T, ADR-0025): the card rail. */
    val tokenServiceUrl: String = "http://token-service.pci:8080",
    val tokenServiceTimeout: Duration = Duration.ofSeconds(15),
    val transit: Transit = Transit(),
) {
    /** The engine's client certificate for connectors and FacePal's connector CA, PEM files rendered by Vault PKI. */
    data class ConnectorTls(
        val certificateFile: String = "/vault/secrets/connector-client.crt",
        val privateKeyFile: String = "/vault/secrets/connector-client.key",
        val caFile: String = "/vault/secrets/connector-ca.crt",
    )

    /** FacePal's instruction key in the HSM (PKCS#11). [allowKeyCreation] is for local runs only. */
    data class Signing(
        val library: String = "/usr/lib/softhsm/libsofthsm2.so",
        val pinFile: String = "/run/facepal/softhsm-pin",
        val slot: Long? = null,
        val slotListIndex: Int? = null,
        val keyAlias: String = "instruction-key-1",
        val allowKeyCreation: Boolean = false,
    )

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

    /** Fee plans, merchants' plans and banks' billing terms (ADR-0036); the engine does not start without them. */
    @Bean
    @ConditionalOnMissingBean
    fun feeSchedule(p: EngineProperties): FeeSchedule = FeeSchedule.load(p.feePlansFile, p.merchantsFile, p.tenantsDir)

    @Bean
    fun billing(jdbc: JdbcClient, schedule: FeeSchedule, clock: Clock) = Billing(jdbc, schedule, clock)

    @Bean
    @ConditionalOnMissingBean
    fun fieldCipher(p: EngineProperties): FieldCipher = VaultTransit(p.transit.address, p.transit.tokenFile, p.transit.key)

    @Bean
    @ConditionalOnMissingBean
    fun bankConnector(p: EngineProperties, builder: RestClient.Builder, mapper: ObjectMapper, clock: Clock): BankConnector {
        if (p.bankMode == "sim") {
            val factory =
                SimpleClientHttpRequestFactory().apply {
                    setConnectTimeout(Duration.ofMillis(500))
                    setReadTimeout(p.bankTimeout)
                }
            return SimBankConnector(builder.clone().baseUrl(p.bankUrl).requestFactory(factory).build())
        }
        require(p.bankMode == "connector") { "transaction-engine.bank-mode must be connector or sim" }
        val s = p.signing
        val index = if (s.slot == null && s.slotListIndex == null) 0 else s.slotListIndex
        val key = InstructionKey({ Pkcs11Token(Pkcs11Config(s.library, s.pinFile, s.slot, index)) }, s.keyAlias, s.allowKeyCreation)
        key.warmUp()
        val http = connectorHttp(p)
        val factory = JdkClientHttpRequestFactory(http).apply { setReadTimeout(p.bankTimeout) }
        return ConnectorBankConnector(
            key::get,
            ConnectorDirectory.load(p.tenantsDir, p.connectorUrls),
            builder.clone().requestFactory(factory).build(),
            mapper,
            clock,
        )
    }

    /** The engine's mutual-TLS client for bank connectors (ADR-0019). */
    private fun connectorHttp(p: EngineProperties): HttpClient {
        val tls =
            SslBundle
                .of(
                    PemSslStoreBundle(
                        PemSslStoreDetails.forCertificate("file:" + p.connectorTls.certificateFile).withPrivateKey(
                            "file:" + p.connectorTls.privateKeyFile,
                        ),
                        PemSslStoreDetails.forCertificate("file:" + p.connectorTls.caFile),
                    ),
                ).createSslContext()
        return HttpClient.newBuilder().sslContext(tls).connectTimeout(Duration.ofSeconds(2)).build()
    }

    /** Connector heartbeats (ADR-0029 2b): the simulator for every bank in `sim` mode. */
    @Bean
    @ConditionalOnMissingBean
    fun healthProbe(p: EngineProperties): HealthProbe {
        if (p.bankMode == "sim") {
            val url = URI(p.bankHealthUrl)
            val http = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build()
            return HttpHealthProbe(HttpHealthProbe.tenantIds(p.tenantsDir).associateWith { url }, http)
        }
        return HttpHealthProbe(
            HttpHealthProbe.connectorUrls(
                p.tenantsDir,
                p.connectorHealthUrls,
            ),
            connectorHttp(p),
            clientCertificateExpiry = {
                HttpHealthProbe.pemExpiry(Path.of(p.connectorTls.certificateFile))
            },
        )
    }

    @Bean
    fun integrationSettings(jdbc: JdbcClient, idempotency: IdempotentResponses, clock: Clock, probe: HealthProbe, mapper: ObjectMapper) =
        IntegrationSettings(jdbc, idempotency, clock, probe, mapper)

    @Bean
    fun integrationMonitor(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        clock: Clock,
        probe: HealthProbe,
        p: EngineProperties,
        settings: IntegrationSettings,
    ) = IntegrationMonitor(
        jdbc,
        tx,
        clock,
        probe,
        HttpHealthProbe.tenantIds(p.tenantsDir),
        StatusNotices(p.statusNoticesFile.takeIf { it.isNotBlank() }?.let { Path.of(it) }),
        settings::limits,
    )

    @Bean
    @ConditionalOnMissingBean
    fun approvalChecker(p: EngineProperties, builder: RestClient.Builder, tls: WorkloadTls): ApprovalChecker {
        val factory = tls.requestFactory("trust-engine", Duration.ofMillis(500), Duration.ofSeconds(2))
        return HttpApprovalChecker(builder.clone().baseUrl(p.trustEngineUrl).requestFactory(factory).build())
    }

    @Bean
    fun paymentEvidence(jdbc: JdbcClient, cipher: FieldCipher, checker: ApprovalChecker, clock: Clock) =
        PaymentEvidence(jdbc, cipher, checker, clock)

    @Bean
    fun messageTrail(jdbc: JdbcClient, bank: BankConnector) = MessageTrail(jdbc, bank)

    @Bean
    fun paymentStates(jdbc: JdbcClient, meters: MeterRegistry, clock: Clock) = PaymentStates(jdbc, meters, clock)

    @Bean
    @ConditionalOnProperty("transaction-engine.worker.enabled", havingValue = "true", matchIfMissing = true)
    fun integrationMonitorJob(monitor: IntegrationMonitor) = IntegrationMonitorJob(monitor)

    @Bean
    @ConditionalOnMissingBean
    fun engineTimings(): EngineTimings = EngineTimings()

    @Bean
    @ConditionalOnMissingBean
    fun merchantEvents(p: EngineProperties, builder: RestClient.Builder, tls: WorkloadTls): MerchantEvents {
        val factory = tls.requestFactory("merchant-api", Duration.ofMillis(500), Duration.ofSeconds(5))
        return HttpMerchantEvents(builder.clone().baseUrl(p.merchantApiUrl).requestFactory(factory).build())
    }

    @Bean
    fun merchantNotifications(jdbc: JdbcClient, tx: TransactionTemplate, mapper: ObjectMapper, clock: Clock, events: MerchantEvents) =
        MerchantNotifications(jdbc, tx, mapper, clock, events)

    @Bean
    fun refunds(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        bank: BankConnector,
        payments: Payments,
        notifications: MerchantNotifications,
        mapper: ObjectMapper,
        clock: Clock,
        p: EngineProperties,
        timings: EngineTimings,
    ) = Refunds(jdbc, tx, outbox, idempotency, bank, payments, notifications, mapper, clock, p.callbackUrl, timings)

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
        notifications: MerchantNotifications,
        exceptions: Exceptions,
        cards: CardRail,
        billing: Billing,
    ) = Payments(
        jdbc,
        tx,
        outbox,
        idempotency,
        bank,
        creditors,
        cipher,
        mapper,
        clock,
        p.callbackUrl,
        notifications,
        exceptions,
        timings,
        cards,
        billing,
    )

    @Bean
    @ConditionalOnMissingBean
    fun cardRail(p: EngineProperties, builder: RestClient.Builder, tls: WorkloadTls): CardRail {
        val factory = tls.requestFactory("token-service", Duration.ofMillis(500), p.tokenServiceTimeout)
        return CardRail(TokenServiceRail(builder.clone().baseUrl(p.tokenServiceUrl).requestFactory(factory).build()))
    }

    @Bean
    @ConditionalOnProperty("transaction-engine.worker.enabled", havingValue = "true", matchIfMissing = true)
    fun worker(
        payments: Payments,
        refunds: Refunds,
        recalls: Recalls,
        notifications: MerchantNotifications,
        @Value("\${transaction-engine.worker.parallelism:8}") parallelism: Int,
    ) = Worker(payments, refunds, recalls, notifications, parallelism)

    @Bean
    fun recalls(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        bank: BankConnector,
        payments: Payments,
        mapper: ObjectMapper,
        clock: Clock,
    ) = Recalls(jdbc, tx, outbox, idempotency, bank, payments, mapper, clock)
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
