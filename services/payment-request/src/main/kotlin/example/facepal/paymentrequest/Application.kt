package example.facepal.paymentrequest

import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.jwk.ECKey
import example.facepal.crypto.JwsSigner
import example.facepal.crypto.Pkcs11Config
import example.facepal.crypto.Pkcs11Token
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.kit.workload.WorkloadTls
import example.facepal.paymentrequest.engine.HttpTransactionEngine
import example.facepal.paymentrequest.engine.TransactionEngine
import example.facepal.paymentrequest.keys.PublishedKeys
import example.facepal.paymentrequest.links.LinkSigner
import example.facepal.paymentrequest.links.QrPayloadFormat
import example.facepal.paymentrequest.links.SignedLinkQr
import example.facepal.paymentrequest.merchants.FileMerchantDirectory
import example.facepal.paymentrequest.merchants.MerchantDirectory
import example.facepal.paymentrequest.requests.PaymentRequests
import example.facepal.paymentrequest.risk.HttpRiskEngine
import example.facepal.paymentrequest.risk.RiskEngine
import example.facepal.paymentrequest.settings.RolloutChanges
import example.facepal.paymentrequest.settings.SdkSettings
import example.facepal.paymentrequest.trust.HttpTrustEngine
import example.facepal.paymentrequest.trust.TrustEngine
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("payment-request")
data class PaymentRequestProperties(
    val linkBase: String = "https://pay.facepal.example",
    val validity: Duration = Duration.ofSeconds(120),
    val merchantsFile: String = "/etc/facepal/merchants.yaml",
    /** tenants/ for the SDK settings each bank's app reads (ADR-0020). */
    val tenantsDir: String = "/etc/facepal/tenants",
    val trustEngineUrl: String = "http://trust-engine:8080",
    val trustEngineTimeout: Duration = Duration.ofSeconds(2),
    val transactionEngineUrl: String = "http://transaction-engine:8080",
    /** The risk engine (stage S): p95 under 100 ms; past this the approval fails closed. */
    val riskEngineUrl: String = "http://risk-engine:8080",
    val riskEngineTimeout: Duration = Duration.ofMillis(500),
    val signing: Signing = Signing(),
) {
    /**
     * FacePal's link key through PKCS#11 (SoftHSM locally, the site HSM in the cloud). The PIN is
     * a file rendered by Vault. [allowKeyCreation] is for the local stack only; in the sites keys
     * come from a key ceremony.
     */
    data class Signing(
        val provider: String = "pkcs11",
        val library: String = "/usr/lib/softhsm/libsofthsm2.so",
        val pinFile: String = "/run/facepal/softhsm-pin",
        val slot: Long? = null,
        val slotListIndex: Int? = null,
        val keyAlias: String = "link-key-1",
        val previousKeyAliases: List<String> = emptyList(),
        /** Keys of other services in the same HSM that belong in FacePal's JWKS: the engine's instruction key (ADR-0019). */
        val publishedKeyAliases: List<String> = listOf("instruction-key-1"),
        val allowKeyCreation: Boolean = false,
    )
}

/** Public keys for the JWKS: the current link key and earlier ones still within their links' life. */
fun interface PublicKeys {
    fun all(): List<ECKey>
}

@SpringBootApplication
@EnableConfigurationProperties(PaymentRequestProperties::class)
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnProperty("payment-request.signing.provider", havingValue = "pkcs11", matchIfMissing = true)
    fun pkcs11Token(p: PaymentRequestProperties): Pkcs11Token {
        val s = p.signing
        val index = if (s.slot == null && s.slotListIndex == null) 0 else s.slotListIndex
        return Pkcs11Token(Pkcs11Config(s.library, s.pinFile, s.slot, index))
    }

    @Bean
    @ConditionalOnProperty("payment-request.signing.provider", havingValue = "pkcs11", matchIfMissing = true)
    fun linkKey(token: Pkcs11Token, p: PaymentRequestProperties): JwsSigner =
        token.signerOrCreate(p.signing.keyAlias, p.signing.allowKeyCreation)

    @Bean
    @ConditionalOnProperty("payment-request.signing.provider", havingValue = "pkcs11", matchIfMissing = true)
    fun publicKeys(token: Pkcs11Token, current: JwsSigner, p: PaymentRequestProperties, clock: Clock): PublicKeys {
        val own = listOf(current.publicJwk) + p.signing.previousKeyAliases.map { token.signer(it).publicJwk }
        return PublishedKeys(own, p.signing.publishedKeyAliases, { a ->
            if (token.has(a)) token.signer(a).publicJwk else null
        }, token::reload, clock)
    }

    @Bean
    fun linkSigner(key: JwsSigner, p: PaymentRequestProperties) = LinkSigner(key, p.linkBase)

    @Bean
    fun rolloutChanges(jdbc: JdbcClient, idempotency: IdempotentResponses, clock: Clock) = RolloutChanges(jdbc, idempotency, clock)

    @Bean
    fun sdkSettings(key: JwsSigner, p: PaymentRequestProperties, clock: Clock, changes: RolloutChanges) =
        SdkSettings(SdkSettings.load(p.tenantsDir), key, clock, rollouts = changes::current)

    @Bean
    @ConditionalOnMissingBean
    fun qrPayloadFormat(): QrPayloadFormat = SignedLinkQr

    @Bean
    @ConditionalOnMissingBean
    fun merchantDirectory(p: PaymentRequestProperties): MerchantDirectory = FileMerchantDirectory(p.merchantsFile)

    @Bean
    @ConditionalOnMissingBean
    fun trustEngine(p: PaymentRequestProperties, builder: RestClient.Builder, tls: WorkloadTls): TrustEngine {
        val factory = tls.requestFactory("trust-engine", Duration.ofMillis(500), p.trustEngineTimeout)
        return HttpTrustEngine(builder.clone().baseUrl(p.trustEngineUrl).requestFactory(factory).build())
    }

    @Bean
    @ConditionalOnMissingBean
    fun transactionEngine(p: PaymentRequestProperties, builder: RestClient.Builder, tls: WorkloadTls): TransactionEngine {
        val factory = tls.requestFactory("transaction-engine", Duration.ofMillis(500), Duration.ofSeconds(2))
        return HttpTransactionEngine(builder.clone().baseUrl(p.transactionEngineUrl).requestFactory(factory).build())
    }

    @Bean
    @ConditionalOnMissingBean
    fun riskEngine(p: PaymentRequestProperties, builder: RestClient.Builder, tls: WorkloadTls): RiskEngine {
        val factory = tls.requestFactory("risk-engine", Duration.ofMillis(200), p.riskEngineTimeout)
        return HttpRiskEngine(builder.clone().baseUrl(p.riskEngineUrl).requestFactory(factory).build())
    }

    @Bean
    fun paymentRequests(
        jdbc: JdbcClient,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        links: LinkSigner,
        qr: QrPayloadFormat,
        merchants: MerchantDirectory,
        trust: TrustEngine,
        engine: TransactionEngine,
        risk: RiskEngine,
        mapper: ObjectMapper,
        clock: Clock,
        p: PaymentRequestProperties,
    ) = PaymentRequests(jdbc, outbox, idempotency, links, qr, merchants, trust, engine, risk, mapper, clock, p.validity)
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
