package example.facepal.trustengine

import example.facepal.kit.workload.WorkloadTls
import example.facepal.trustengine.approval.ApprovalVerifier
import example.facepal.trustengine.approval.DeviceDirectory
import example.facepal.trustengine.approval.EvidenceJudge
import example.facepal.trustengine.approval.KeptApproval
import example.facepal.trustengine.approval.ReplayStore
import example.facepal.trustengine.approval.ThresholdSource
import example.facepal.trustengine.devices.HttpDeviceDirectory
import example.facepal.trustengine.replay.RedisReplayStore
import example.facepal.trustengine.tenants.TenantThresholds
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.web.client.RestClient
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration

@ConfigurationProperties("trust")
data class TrustProperties(
    /** The FPID vault in this cell: device keys and their status (stage K). */
    val fpidVaultUrl: String = "http://fpid-vault:8080",
    /** tenants/ as mounted into the container. */
    val tenantsDir: String = "/etc/facepal/tenants",
    /** Used for a tenant whose file sets no face_check thresholds. */
    val defaultThresholds: DefaultThresholds = DefaultThresholds(),
) {
    data class DefaultThresholds(
        val minMatch: BigDecimal = BigDecimal("0.90"),
        val minLiveness: BigDecimal = BigDecimal("0.90"),
        val minRppg: BigDecimal = BigDecimal("0.60"),
        val maxDeepfake: BigDecimal = BigDecimal("0.10"),
    )
}

@SpringBootApplication
@EnableConfigurationProperties(TrustProperties::class)
class Application {
    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    @ConditionalOnMissingBean
    fun deviceDirectory(p: TrustProperties, tls: WorkloadTls): DeviceDirectory =
        // No timeouts, as before ADR-0052 (the payment request service bounds the whole check).
        HttpDeviceDirectory(
            p.fpidVaultUrl,
            RestClient.builder().requestFactory(tls.requestFactory("fpid-vault", Duration.ZERO, Duration.ZERO)),
        )

    @Bean
    @ConditionalOnMissingBean
    fun replayStore(redis: StringRedisTemplate): ReplayStore = RedisReplayStore(redis)

    @Bean
    fun thresholds(p: TrustProperties): ThresholdSource = TenantThresholds.load(p.tenantsDir, p.defaultThresholds)

    @Bean
    fun evidenceJudge(thresholds: ThresholdSource) = EvidenceJudge(thresholds)

    @Bean
    fun keptApproval(devices: DeviceDirectory) = KeptApproval(devices)

    @Bean
    fun approvalVerifier(devices: DeviceDirectory, replay: ReplayStore, thresholds: ThresholdSource, clock: Clock) =
        ApprovalVerifier(devices, replay, thresholds, clock)
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
