package example.facepal.dashboardbff

import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.actions.HttpGatewayClient
import example.facepal.dashboardbff.admin.HttpKeycloakAdmin
import example.facepal.dashboardbff.admin.KeycloakAdmin
import example.facepal.dashboardbff.auth.OidcClient
import example.facepal.dashboardbff.policy.OpaPolicy
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reads.GatewayHealth
import example.facepal.dashboardbff.signing.ActorHeaders
import example.facepal.dashboardbff.signing.TransitJwsSigner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.scheduling.annotation.EnableScheduling
import java.time.Clock
import java.time.Duration

/**
 * One dashboard BFF per bank (ADR-0026): [tenant] is that bank. Secrets (the OIDC and gateway
 * client secrets, the Vault token) are files rendered by the Vault agent, never values here.
 */
@ConfigurationProperties("dashboard-bff")
data class DashboardProperties(
    val tenant: String = "",
    /** The dashboard's own origin, e.g. https://sbka.dashboard.sandbox.facepal.example; redirect_uri is built from it. */
    val publicUrl: String = "http://localhost:8080",
    /** The built dashboard (index.html and assets/); empty serves no pages (ADR-0032). */
    val staticDir: String = "",
    val session: Session = Session(),
    val oidc: Oidc = Oidc(),
    val opa: Opa = Opa(),
    val transit: Transit = Transit(),
    val gateway: Gateway = Gateway(),
    val keycloakAdmin: KeycloakAdmin = KeycloakAdmin(),
    val siem: Siem = Siem(),
    val relay: Relay = Relay(),
    val sftp: Sftp = Sftp(),
) {
    /** AD-04: 15 minutes idle, 8 hours at most; a sign-in must finish within [loginTimeout]. */
    data class Session(
        val idle: Duration = Duration.ofMinutes(15),
        val maximum: Duration = Duration.ofHours(8),
        val loginTimeout: Duration = Duration.ofMinutes(10),
        /** Off only for plain-HTTP local runs; `__Host-` cookies need Secure. */
        val secureCookies: Boolean = true,
    )

    /** The bank's Keycloak realm `bank-<tenant>` (platform/security/keycloak). */
    data class Oidc(
        val issuer: String = "",
        val authorizationEndpoint: String = "",
        val tokenEndpoint: String = "",
        val jwksUri: String = "",
        val endSessionEndpoint: String = "",
        val clientId: String = "dashboard-bff",
        val clientSecretFile: String = "/vault/secrets/oidc-client-secret",
        /** `amr` values that prove a second factor (Keycloak's AMR mapper reference values). */
        val mfaMethods: List<String> = listOf("otp", "mfa", "hwk", "swk", "sc"),
        val timeout: Duration = Duration.ofSeconds(5),
    )

    /** The OPA sidecar; every decision fails closed. */
    data class Opa(val url: String = "http://127.0.0.1:8181", val timeout: Duration = Duration.ofMillis(500))

    /** Vault Transit key `dashboard-bff` (ecdsa-p256, not exportable) signs the actor headers. */
    data class Transit(
        val address: String = "http://vault.vault:8200",
        val tokenFile: String = "/vault/secrets/token",
        val key: String = "dashboard-bff",
        val mount: String = "transit",
        val timeout: Duration = Duration.ofSeconds(2),
    )

    /** The FacePal Gateway through the edge (gateway-v1), OAuth 2.0 client credentials. */
    data class Gateway(
        val url: String = "https://gateway.facepal.example/v1",
        val tokenUrl: String = "",
        val clientId: String = "",
        val clientSecretFile: String = "/vault/secrets/gateway-client-secret",
        val timeout: Duration = Duration.ofSeconds(10),
    )

    /** The bank realm's admin API for approved role changes (AD-02, ADR-0031), client credentials. */
    data class KeycloakAdmin(
        /** Keycloak's base URL, e.g. https://sso.sbka.facepal.example (the admin API is under /admin/realms). */
        val url: String = "",
        val realm: String = "",
        val tokenUrl: String = "",
        val clientId: String = "dashboard-bff-admin",
        val clientSecretFile: String = "/vault/secrets/keycloak-admin-secret",
        val timeout: Duration = Duration.ofSeconds(5),
    )

    /** RP-F2 (ADR-0074): the bank's SFTP server for scheduled reports; an empty address offers none. */
    data class Sftp(
        /** host:port, e.g. files.sbka.bank.example:22. */
        val address: String = "",
        val user: String = "",
        /** The private key the dashboard signs in with, rendered by the Vault agent. */
        val keyFile: String = "/vault/secrets/sftp-key",
        /** The server's public host key, as in a known_hosts file: `ecdsa-sha2-nistp256 AAAA...`. */
        val hostKey: String = "",
        /** Where files go; empty is the directory the server opens. */
        val directory: String = "",
        val timeout: Duration = Duration.ofSeconds(20),
    )

    /**
     * AD-06: audit entries forwarded to the bank's SIEM as RFC 5424 syslog over TLS (RFC 5425).
     * Off while [address] is empty. `tcp` without TLS is for local tests only.
     */
    /** NT-02 (ADR-0046): the bank's notification relay for email, SMS and chat; empty sends nothing. */
    data class Relay(
        /** e.g. https://notify.sbka.bank.example/messages */
        val url: String = "",
        /** PEM file with the CA that signed the relay's certificate; the JDK's trust store when empty. */
        val caFile: String = "",
        val timeout: Duration = Duration.ofSeconds(5),
    )

    data class Siem(
        /** host:port, e.g. siem.sbka.bank.example:6514. */
        val address: String = "",
        val transport: String = "tls",
        /** PEM file with the CA that signed the SIEM's certificate; the JDK's trust store when empty. */
        val caFile: String = "",
        val every: Duration = Duration.ofSeconds(5),
        val batch: Int = 500,
        val timeout: Duration = Duration.ofSeconds(10),
    )
}

@SpringBootApplication
@EnableConfigurationProperties(DashboardProperties::class)
@EnableScheduling
class Application {
    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun oidcClient(p: DashboardProperties, clock: Clock) = OidcClient(p.oidc, p.publicUrl.trimEnd('/') + "/auth/callback", clock)

    @Bean
    @ConditionalOnMissingBean
    fun policy(p: DashboardProperties): Policy = OpaPolicy(p.opa.url, p.opa.timeout)

    @Bean
    @ConditionalOnMissingBean
    fun actorHeaders(p: DashboardProperties, clock: Clock): ActorHeaders {
        require(p.tenant.isNotBlank()) { "dashboard-bff.tenant is required: one BFF serves one bank" }
        val t = p.transit
        return ActorHeaders(TransitJwsSigner(t.address, t.tokenFile, t.key, t.mount, t.timeout), p.tenant, clock)
    }

    @Bean
    @ConditionalOnMissingBean
    fun gatewayClient(p: DashboardProperties, clock: Clock, health: GatewayHealth): GatewayClient =
        HttpGatewayClient(p.gateway, clock, health)

    @Bean
    @ConditionalOnMissingBean
    fun keycloakAdmin(p: DashboardProperties, clock: Clock): KeycloakAdmin = HttpKeycloakAdmin(p.keycloakAdmin, clock)
}

fun main(args: Array<String>) {
    if (System.getenv("FACEPAL_MIGRATE_ONLY") == "true") {
        val n = Migrate.fromEnvironment(System.getenv())
        println("{\"message\":\"migrations applied\",\"count\":$n,\"service\":\"dashboard-bff\"}")
        return
    }
    runApplication<Application>(*args)
}
