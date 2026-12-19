package example.facepal.reconciliation

import example.facepal.kit.workload.WorkloadTls
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.web.client.RestClient
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/** Settings (ADR-0034). The business day is counted in [zone]; iBURAQ's file covers one such day. */
@ConfigurationProperties("reconciliation")
data class ReconciliationProperties(
    /** The transaction engine in this cell. */
    val engineUrl: String = "http://transaction-engine:8080",
    /** The tenant files (tenants/<id>.yaml): each bank's BIC and cell. */
    val tenantsDir: String = "/etc/facepal/tenants",
    /** Only banks of this cell are reconciled here; empty: every bank in the directory. */
    val cell: String = "",
    val zone: String = "UTC",
    /** FacePal settlements this close to midnight wait for the next day's file. */
    val carryWindow: Duration = Duration.ofMinutes(10),
    /** Outcomes per call to the engine (its limit is 1,000). */
    val batchSize: Int = 1000,
    /**
     * Batches of outcomes sent to the engine at once. Each payment is its own transaction there,
     * so four in flight finalise a million payments in under two minutes instead of nine (V.6).
     */
    val outcomesInFlight: Int = 4,
    /** Start a run as soon as both files of a date are in. */
    val autoRun: Boolean = true,
    val maxFileBytes: Long = 512L * 1024 * 1024,
    /** Bytes per part of a connector's upload (ADR-0035); the last part is shorter. */
    val partSize: Int = 1 shl 20,
    /** An upload not completed in this time is deleted. */
    val uploadExpiry: Duration = Duration.ofHours(24),
    /** Where RP-21 to RP-24 are read (ADR-0039); none locally, where they answer 503. */
    val lakehouse: Lakehouse = Lakehouse(),
) {
    val zoneId: ZoneId get() = ZoneId.of(zone)

    /** Trino's JDBC URL (catalog iceberg), this cell's read-only user and its password file from Vault. */
    data class Lakehouse(val url: String = "", val user: String = "", val passwordFile: String = "")
}

@SpringBootApplication
@EnableConfigurationProperties(ReconciliationProperties::class)
class Application {
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun tenants(p: ReconciliationProperties) = Tenants.load(p.tenantsDir, p.cell)

    @Bean
    fun engine(p: ReconciliationProperties, builder: RestClient.Builder, tls: WorkloadTls): Engine =
        // No timeouts, as before ADR-0052: the engine answers a whole file's matches in one response.
        HttpEngine(
            builder.baseUrl(p.engineUrl).requestFactory(tls.requestFactory("transaction-engine", Duration.ZERO, Duration.ZERO)).build(),
        )

    @Bean
    fun lakehouseReports(p: ReconciliationProperties, tenants: Tenants) = LakehouseReports(LakehouseReports.pool(p.lakehouse)) {
        tenants.find(it) != null
    }

    /** Runs started by a file's arrival or by hand; one thread each (virtual). */
    @Bean(destroyMethod = "shutdown")
    fun runExecutor(): ExecutorService = Executors.newVirtualThreadPerTaskExecutor()
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
