package example.facepal.kit

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.kit.workload.CallerFilter
import example.facepal.kit.workload.Callers
import example.facepal.kit.workload.WorkloadFiles
import example.facepal.kit.workload.WorkloadTls
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.ssl.SslBundles
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered
import org.springframework.core.env.Environment

@AutoConfiguration
@Import(ProblemHandler::class)
@EnableConfigurationProperties(HttpLimits::class)
class ServiceKitAutoConfiguration {
    @Bean
    fun hardeningFilter(mapper: ObjectMapper, limits: HttpLimits): FilterRegistrationBean<HardeningFilter> =
        FilterRegistrationBean(HardeningFilter(mapper, limits)).apply { order = Ordered.HIGHEST_PRECEDENCE + 5 }

    @Bean
    @ConditionalOnClass(name = ["org.apache.catalina.startup.Tomcat"])
    fun tomcatHardening(): WebServerFactoryCustomizer<TomcatServletWebServerFactory> =
        WebServerFactoryCustomizer { it.addEngineValves(NosniffValve()) }

    @Bean
    fun traceContextFilter(): FilterRegistrationBean<TraceContextFilter> =
        FilterRegistrationBean(TraceContextFilter()).apply { order = Ordered.HIGHEST_PRECEDENCE }

    /** Workload identity between services (ADR-0052): on when WORKLOAD_TLS_DIR is set. */
    @Bean
    fun workloadTls(env: Environment, bundles: ObjectProvider<SslBundles>): WorkloadTls {
        val dir = WorkloadFiles.dir(env)
        return WorkloadTls(
            bundles = dir?.let { bundles.getObject() },
            callers = Callers.load(),
            self = dir?.let { WorkloadTls.selfFrom(it) },
            testCallers = WorkloadTls.parseTestCallers(WorkloadFiles.testCallers(env)),
        )
    }

    @Bean
    fun callerFilter(tls: WorkloadTls, mapper: ObjectMapper) = CallerFilter(tls, mapper)

    @Bean
    fun callerFilterRegistration(filter: CallerFilter): FilterRegistrationBean<CallerFilter> =
        FilterRegistrationBean(filter).apply { order = Ordered.HIGHEST_PRECEDENCE + 2 }

    @Bean
    fun idempotencyKeyFilter(mapper: ObjectMapper): FilterRegistrationBean<IdempotencyKeyFilter> =
        FilterRegistrationBean(IdempotencyKeyFilter(mapper)).apply { order = Ordered.HIGHEST_PRECEDENCE + 10 }
}
