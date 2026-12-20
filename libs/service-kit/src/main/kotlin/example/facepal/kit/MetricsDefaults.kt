package example.facepal.kit

import org.springframework.boot.SpringApplication
import org.springframework.boot.env.EnvironmentPostProcessor
import org.springframework.core.env.ConfigurableEnvironment
import org.springframework.core.env.MapPropertySource

/**
 * Request latency histograms for every service, so the p95 alert rules in
 * platform/observability/rules have buckets to read, and an `application` tag on every meter
 * (the service's name), which the rules and the Grafana dashboard select on. Added last: any setting a service makes wins.
 * Bounded from 5 ms to 10 s to keep the number of buckets per route small.
 */
class MetricsDefaults : EnvironmentPostProcessor {
    override fun postProcessEnvironment(environment: ConfigurableEnvironment, application: SpringApplication) {
        val p = "management.metrics.distribution"
        environment.propertySources.addLast(
            MapPropertySource(
                "facepalMetricsDefaults",
                mapOf(
                    "$p.percentiles-histogram.http.server.requests" to "true",
                    "$p.minimum-expected-value.http.server.requests" to "5ms",
                    "$p.maximum-expected-value.http.server.requests" to "10s",
                    "management.metrics.tags.application" to "\${spring.application.name:facepal-service}",
                ),
            ),
        )
    }
}
