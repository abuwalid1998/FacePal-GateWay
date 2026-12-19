package example.facepal.kit

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory
import org.springframework.boot.web.server.WebServerFactoryCustomizer
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered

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

    @Bean
    fun idempotencyKeyFilter(mapper: ObjectMapper): FilterRegistrationBean<IdempotencyKeyFilter> =
        FilterRegistrationBean(IdempotencyKeyFilter(mapper)).apply { order = Ordered.HIGHEST_PRECEDENCE + 10 }
}
