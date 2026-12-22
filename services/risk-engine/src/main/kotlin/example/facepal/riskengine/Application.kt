package example.facepal.riskengine

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.data.Outbox
import example.facepal.data.ServiceCalendars
import example.facepal.kit.workload.WorkloadTls
import example.facepal.riskengine.api.Alerts
import example.facepal.riskengine.api.Assessments
import example.facepal.riskengine.api.Cases
import example.facepal.riskengine.api.FaceChecks
import example.facepal.riskengine.api.Rules
import example.facepal.riskengine.api.Watchlists
import example.facepal.riskengine.features.BatchFeatures
import example.facepal.riskengine.features.BatchValues
import example.facepal.riskengine.features.FeastBatchFeatures
import example.facepal.riskengine.features.FeatureSpec
import example.facepal.riskengine.features.FeatureState
import example.facepal.riskengine.features.RedisFeatureState
import example.facepal.riskengine.model.CanarySplit
import example.facepal.riskengine.model.ModelOutcome
import example.facepal.riskengine.model.RiskModel
import example.facepal.riskengine.model.V2RiskModel
import example.facepal.riskengine.policy.RiskPolicy
import example.facepal.riskengine.policy.RulePolicies
import example.facepal.riskengine.policy.TenantPolicies
import io.micrometer.core.instrument.MeterRegistry
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

@ConfigurationProperties("risk")
data class RiskProperties(
    /** ml/features/features.yaml as mounted into the container. */
    val featuresFile: String = "/etc/facepal/risk/features.yaml",
    val tenantsDir: String = "/etc/facepal/tenants",
    /** The live KServe InferenceService; empty: rules only. */
    val modelUrl: String = "",
    val modelTimeout: Duration = Duration.ofMillis(40),
    /** The canary InferenceService, which reports its share in its metadata (ADR-0054); empty: none. */
    val canaryModelUrl: String = "",
    /** The shadow InferenceService, scored after answering; empty: no shadow. */
    val shadowModelUrl: String = "",
    val shadowTimeout: Duration = Duration.ofMillis(250),
    /** The Feast feature server; empty: merchant features unknown. */
    val feastUrl: String = "",
    val feastTimeout: Duration = Duration.ofMillis(15),
)

/** The workloads the engine calls in the ml zone (contracts/callers.yaml, ADR-0054). */
private const val MODEL = "risk-model"
private const val FEAST = "feast-feature-server"
private val CONNECT: Duration = Duration.ofMillis(200)

@SpringBootApplication
@EnableScheduling
@EnableConfigurationProperties(RiskProperties::class)
class Application {
    private val log = LoggerFactory.getLogger(javaClass)

    @Bean
    @ConditionalOnMissingBean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun featureSpec(p: RiskProperties): FeatureSpec = FeatureSpec.load(File(p.featuresFile))

    @Bean
    fun policies(p: RiskProperties): Map<String, RiskPolicy> =
        TenantPolicies.load(File(p.tenantsDir)).also { log.info("risk policies loaded for {} banks", it.size) }

    @Bean
    @ConditionalOnMissingBean
    fun featureState(redis: StringRedisTemplate): FeatureState = RedisFeatureState(redis)

    @Bean
    @ConditionalOnMissingBean
    fun batchFeatures(p: RiskProperties, mapper: ObjectMapper, tls: WorkloadTls): BatchFeatures = if (p.feastUrl.isBlank()) {
        BatchFeatures { BatchValues() }
    } else {
        tls.requireHttps(FEAST, p.feastUrl)
        FeastBatchFeatures(p.feastUrl, mapper, p.feastTimeout, tls.httpClient(FEAST, CONNECT))
    }

    /**
     * The live model, and the canary's share of payments when a canary runs (ADR-0054). Live,
     * canary and shadow are the `risk-model` workload in `ml`: with workload TLS the engine
     * presents its SVID and accepts only that one (W4-16).
     */
    @Bean
    @ConditionalOnMissingBean(name = ["liveModel"])
    fun liveModel(p: RiskProperties, spec: FeatureSpec, mapper: ObjectMapper, tls: WorkloadTls): RiskModel {
        if (p.modelUrl.isBlank()) return RiskModel { _, _ -> ModelOutcome.Unavailable("not_configured", 0) }
        val live = model(p.modelUrl, p.modelTimeout, spec, mapper, tls)
        return if (p.canaryModelUrl.isBlank()) live else CanarySplit(live, model(p.canaryModelUrl, p.modelTimeout, spec, mapper, tls))
    }

    private fun model(url: String, timeout: Duration, spec: FeatureSpec, mapper: ObjectMapper, tls: WorkloadTls): V2RiskModel {
        tls.requireHttps(MODEL, url)
        return V2RiskModel(url, spec.featureSet, spec.names.size, mapper, timeout, http = tls.httpClient(MODEL, CONNECT))
    }

    @Bean
    fun shadowRunner(): ExecutorService = Executors.newVirtualThreadPerTaskExecutor()

    @Bean
    fun assessments(
        jdbc: JdbcClient,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        tx: TransactionTemplate,
        spec: FeatureSpec,
        rulePolicies: RulePolicies,
        state: FeatureState,
        batch: BatchFeatures,
        @Qualifier("liveModel") live: RiskModel,
        p: RiskProperties,
        @Qualifier("shadowRunner") runner: ExecutorService,
        mapper: ObjectMapper,
        tls: WorkloadTls,
        clock: Clock,
        meters: MeterRegistry,
        faceChecks: FaceChecks,
        alerts: Alerts,
        watchlists: Watchlists,
    ): Assessments {
        val shadow = p.shadowModelUrl.takeIf {
            it.isNotBlank()
        }?.let { model(it, p.shadowTimeout, spec, mapper, tls) }
        return Assessments(
            jdbc, outbox, idempotency, tx, spec, rulePolicies, state, batch, live, shadow, runner, mapper, clock, meters, faceChecks,
            alerts, watchlists,
        )
    }

    /** ADR-0041: the Fraud centre's alert queue, raised by the assessments. */
    @Bean
    fun alerts(
        jdbc: JdbcClient,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        mapper: ObjectMapper,
        clock: Clock,
        tx: TransactionTemplate,
        calendars: ServiceCalendars,
    ): Alerts = Alerts(jdbc, outbox, idempotency, mapper, clock, tx, calendars)

    /** The tenant files' `risk` blocks with the approved rule changes (FD-08); [policies] checked them at start. */
    @Bean
    fun rulePolicies(p: RiskProperties, policies: Map<String, RiskPolicy>, jdbc: JdbcClient, clock: Clock): RulePolicies =
        RulePolicies(RulePolicies.load(File(p.tenantsDir)).filterKeys { it in policies }, jdbc, clock)

    @Bean
    fun watchlists(jdbc: JdbcClient, idempotency: IdempotentResponses, mapper: ObjectMapper, clock: Clock): Watchlists =
        Watchlists(jdbc, idempotency, mapper, clock)

    @Bean
    fun rules(
        jdbc: JdbcClient,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        mapper: ObjectMapper,
        clock: Clock,
        rulePolicies: RulePolicies,
    ): Rules = Rules(jdbc, outbox, idempotency, mapper, clock, rulePolicies)

    @Bean
    fun ruleDecisions(rules: Rules, tx: TransactionTemplate) = ApplicationRunner { rules.decide(tx) }

    @Bean
    fun cases(
        jdbc: JdbcClient,
        outbox: Outbox,
        idempotency: IdempotentResponses,
        mapper: ObjectMapper,
        clock: Clock,
        alerts: Alerts,
    ): Cases = Cases(jdbc, outbox, idempotency, mapper, clock, alerts)

    /** ADR-0040: the same store, read by the dashboard through gateway-api. */
    @Bean
    fun faceChecks(jdbc: JdbcClient, outbox: Outbox, idempotency: IdempotentResponses, mapper: ObjectMapper, clock: Clock): FaceChecks =
        FaceChecks(jdbc, outbox, idempotency, mapper, clock)
}

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
