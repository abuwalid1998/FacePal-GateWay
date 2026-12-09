package example.facepal.fpidvault

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.fpidvault.enrolment.AttestationVerifier
import example.facepal.fpidvault.enrolment.Enrolments
import example.facepal.fpidvault.enrolment.EvidenceChecker
import example.facepal.fpidvault.enrolment.HttpEvidenceChecker
import example.facepal.fpidvault.enrolment.SandboxOnlyAttestation
import example.facepal.fpidvault.tenants.FileTenantDirectory
import example.facepal.fpidvault.tenants.TenantDirectory
import example.facepal.fpidvault.vault.FieldCipher
import example.facepal.fpidvault.vault.VaultTransit
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.http.client.SimpleClientHttpRequestFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("fpid-vault")
data class FpidVaultProperties(
    val tenantsDir: String = "/etc/facepal/tenants",
    val trustEngineUrl: String = "http://trust-engine:8080",
    val trustEngineTimeout: Duration = Duration.ofSeconds(2),
    val transit: Transit = Transit(),
) {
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
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun tenantDirectory(p: FpidVaultProperties): TenantDirectory = FileTenantDirectory(p.tenantsDir)

    @Bean
    @ConditionalOnMissingBean
    fun fieldCipher(p: FpidVaultProperties, builder: RestClient.Builder): FieldCipher {
        val t = p.transit
        val client = builder.clone().baseUrl(t.address).requestFactory(factory(t.timeout)).build()
        return VaultTransit(client, t.tokenFile, t.key, t.mount, t.hmacKeyVersion)
    }

    @Bean
    @ConditionalOnMissingBean
    fun attestationVerifier(): AttestationVerifier = SandboxOnlyAttestation()

    @Bean
    @ConditionalOnMissingBean
    fun evidenceChecker(p: FpidVaultProperties, builder: RestClient.Builder): EvidenceChecker =
        HttpEvidenceChecker(builder.clone().baseUrl(p.trustEngineUrl).requestFactory(factory(p.trustEngineTimeout)).build())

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
    ) = Enrolments(jdbc, tx, outbox, idempotency, tenants, cipher, attestation, evidence, mapper, clock)

    private fun factory(read: Duration) = SimpleClientHttpRequestFactory().apply {
        setConnectTimeout(Duration.ofMillis(500))
        setReadTimeout(read)
    }
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
