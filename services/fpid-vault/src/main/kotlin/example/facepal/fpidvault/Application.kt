package example.facepal.fpidvault

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.Money
import example.facepal.crypto.FieldCipher
import example.facepal.crypto.VaultTransit
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.fpidvault.cards.Cards
import example.facepal.fpidvault.cards.HttpTokenService
import example.facepal.fpidvault.cards.TokenService
import example.facepal.fpidvault.crypto.AndroidKeyAttestation
import example.facepal.fpidvault.crypto.AppAttest
import example.facepal.fpidvault.crypto.FileIntegrityKeys
import example.facepal.fpidvault.crypto.HttpStatusList
import example.facepal.fpidvault.crypto.PlatformAttestation
import example.facepal.fpidvault.crypto.PlayIntegrity
import example.facepal.fpidvault.crypto.TrustAnchors
import example.facepal.fpidvault.customers.Customers
import example.facepal.fpidvault.customers.HttpLiveLimits
import example.facepal.fpidvault.customers.IburaqCap
import example.facepal.fpidvault.customers.LimitCeiling
import example.facepal.fpidvault.customers.LiveLimits
import example.facepal.fpidvault.enrolment.AttestationVerifier
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.EvidenceChecker
import example.facepal.fpidvault.enrolment.HttpEvidenceChecker
import example.facepal.fpidvault.tenants.FileTenantDirectory
import example.facepal.fpidvault.tenants.TenantDirectory
import example.facepal.kit.workload.WorkloadTls
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.io.File
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("fpid-vault")
data class FpidVaultProperties(
    val tenantsDir: String = "/etc/facepal/tenants",
    val trustEngineUrl: String = "http://trust-engine:8080",
    val trustEngineTimeout: Duration = Duration.ofSeconds(2),
    val riskEngineUrl: String = "http://risk-engine:8080",
    val riskEngineTimeout: Duration = Duration.ofSeconds(1),
    val tokenServiceUrl: String = "http://token-service.pci:8080",
    val tokenServiceTimeout: Duration = Duration.ofSeconds(15),
    val transit: Transit = Transit(),
    val attestation: Attestation = Attestation(),
    val iburaq: Iburaq = Iburaq(),
) {
    /**
     * The iBURAQ caps on a customer's FacePal limits (CU-04, ADR-0043), per currency. The default
     * is the launch figure (Instructions No. 7 of 2024); the PMA has amended it since, so every
     * site sets the current one. A currency with no cap is bounded by the bank's limits alone.
     */
    data class Iburaq(val caps: Map<String, IburaqCap> = mapOf("ILS" to IburaqCap("1000.00", "4000.00")))

    /**
     * Platform attestation (ADR-0020). [allowSandbox] is off unless a local or sandbox deployment
     * turns it on; production refuses sandbox attestations whatever the bank's file says.
     */
    data class Attestation(
        val allowSandbox: Boolean = false,
        val googleRootsFile: String? = null,
        val statusListUrl: String = "https://android.googleapis.com/attestation/status",
        val integrityKeysDir: String = "/vault/secrets/play-integrity",
        val appleRootFile: String? = null,
    )

    /** Vault Transit (ADR-0015). The token file is rendered and renewed by the Vault agent. */
    data class Transit(
        val address: String = "http://vault.vault:8200",
        val tokenFile: String = "/vault/secrets/token",
        val key: String = "fpid-vault",
        val mount: String = "transit",
        val hmacKeyVersion: Int = 1,
        val timeout: Duration = Duration.ofSeconds(2),
    )
}

@SpringBootApplication
@EnableConfigurationProperties(FpidVaultProperties::class)
@EnableScheduling
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun tenantDirectory(p: FpidVaultProperties): TenantDirectory = FileTenantDirectory(p.tenantsDir)

    @Bean
    @ConditionalOnMissingBean
    fun fieldCipher(p: FpidVaultProperties): FieldCipher =
        p.transit.let { VaultTransit(it.address, it.tokenFile, it.key, it.mount, it.hmacKeyVersion, it.timeout) }

    @Bean
    @ConditionalOnMissingBean
    fun attestationVerifier(p: FpidVaultProperties, clock: Clock): AttestationVerifier {
        val a = p.attestation
        val googleRoots = TrustAnchors.googleRoots(
            a.googleRootsFile?.let { File(it).readText() } ?: TrustAnchors.classpath("/attestation/google-hardware-attestation-roots.json"),
        )
        // Apple's root is configured per deployment; without it App Attest is refused, not trusted.
        val appleRoot = a.appleRootFile?.takeIf { it.isNotBlank() && File(it).isFile }?.let { TrustAnchors.pem(File(it).readText()) }
        if (appleRoot ==
            null
        ) {
            LoggerFactory.getLogger(Application::class.java).warn("no Apple App Attestation root: App Attest enrolments are refused")
        }
        return PlatformAttestation(
            android = AndroidKeyAttestation(googleRoots, HttpStatusList(a.statusListUrl, clock)),
            playIntegrity = PlayIntegrity(),
            integrityKeys = FileIntegrityKeys(a.integrityKeysDir),
            appAttest = appleRoot?.let { AppAttest(it) },
            allowSandbox = a.allowSandbox,
            clock = clock,
        )
    }

    @Bean
    @ConditionalOnMissingBean
    fun evidenceChecker(p: FpidVaultProperties, builder: RestClient.Builder, tls: WorkloadTls): EvidenceChecker = HttpEvidenceChecker(
        builder.clone().baseUrl(
            p.trustEngineUrl,
        ).requestFactory(tls.requestFactory("trust-engine", CONNECT, p.trustEngineTimeout)).build(),
    )

    @Bean
    @ConditionalOnMissingBean
    fun tokenService(p: FpidVaultProperties, builder: RestClient.Builder, mapper: ObjectMapper, tls: WorkloadTls): TokenService =
        HttpTokenService(
            builder.clone().baseUrl(
                p.tokenServiceUrl,
            ).requestFactory(tls.requestFactory("token-service", CONNECT, p.tokenServiceTimeout)).build(),
            mapper,
        )

    @Bean
    fun cards(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        idempotency: IdempotentResponses,
        cipher: FieldCipher,
        tokens: TokenService,
        mapper: ObjectMapper,
        clock: Clock,
    ) = Cards(jdbc, tx, idempotency, cipher, tokens, mapper, clock)

    @Bean
    fun enrolments(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        tenants: TenantDirectory,
        cipher: FieldCipher,
        attestation: AttestationVerifier,
        evidence: EvidenceChecker,
        mapper: ObjectMapper,
        clock: Clock,
        cards: Cards,
        limits: LimitCeiling,
    ) = Enrolments(jdbc, tx, outbox, idempotency, tenants, cipher, attestation, evidence, mapper, clock, cards, limits)

    @Bean
    @ConditionalOnMissingBean
    fun liveLimits(p: FpidVaultProperties, builder: RestClient.Builder, tls: WorkloadTls): LiveLimits = HttpLiveLimits(
        builder.clone().baseUrl(p.riskEngineUrl).requestFactory(tls.requestFactory("risk-engine", CONNECT, p.riskEngineTimeout)).build(),
    )

    @Bean
    fun limitCeiling(tenants: TenantDirectory, p: FpidVaultProperties, live: LiveLimits): LimitCeiling {
        p.iburaq.caps.forEach { (currency, cap) ->
            require(Regex("^[A-Z]{3}$").matches(currency)) { "fpid-vault.iburaq.caps: $currency is not an ISO 4217 code" }
            require(Money.isValidAmount(cap.perPayment) && Money.isValidAmount(cap.perDay)) {
                "fpid-vault.iburaq.caps.$currency: decimal strings with two fraction digits"
            }
        }
        return LimitCeiling(tenants, p.iburaq.caps, live)
    }

    @Bean
    fun customers(
        jdbc: JdbcClient,
        tx: TransactionTemplate,
        idempotency: IdempotentResponses,
        limits: LimitCeiling,
        mapper: ObjectMapper,
        clock: Clock,
    ) = Customers(jdbc, tx, idempotency, limits, mapper, clock)

    private companion object {
        val CONNECT: Duration = Duration.ofMillis(500)
    }
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
