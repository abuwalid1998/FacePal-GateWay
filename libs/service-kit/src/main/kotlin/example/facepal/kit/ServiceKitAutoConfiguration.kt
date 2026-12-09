package example.facepal.kit

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.web.servlet.FilterRegistrationBean
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.core.Ordered

@AutoConfiguration
@Import(ProblemHandler::class)
class ServiceKitAutoConfiguration {
    @Bean
    fun traceContextFilter(): FilterRegistrationBean<TraceContextFilter> =
        FilterRegistrationBean(TraceContextFilter()).apply { order = Ordered.HIGHEST_PRECEDENCE }

    @Bean
    fun idempotencyKeyFilter(mapper: ObjectMapper): FilterRegistrationBean<IdempotencyKeyFilter> =
        FilterRegistrationBean(IdempotencyKeyFilter(mapper)).apply { order = Ordered.HIGHEST_PRECEDENCE + 10 }
}
