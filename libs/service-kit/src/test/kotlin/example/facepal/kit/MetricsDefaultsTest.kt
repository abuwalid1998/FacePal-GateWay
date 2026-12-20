package example.facepal.kit

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment

/**
 * The latency alerts (platform/observability/rules) read request histograms, which Spring does
 * not publish unless asked. Every service gets them by default, bounded so the bucket count stays
 * small; a service can still set its own values.
 */
class MetricsDefaultsTest {
    private val key = "management.metrics.distribution.percentiles-histogram.http.server.requests"

    @Test
    fun `SD-4-12 every service publishes request latency histograms for the p95 alerts`() {
        val env = StandardEnvironment()
        MetricsDefaults().postProcessEnvironment(env, SpringApplication())
        assertThat(env.getProperty(key)).isEqualTo("true")
        assertThat(env.getProperty("management.metrics.distribution.minimum-expected-value.http.server.requests")).isEqualTo("5ms")
        assertThat(env.getProperty("management.metrics.distribution.maximum-expected-value.http.server.requests")).isEqualTo("10s")
    }

    @Test
    fun `SD-4-12 every meter carries the service's name as its application tag`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(MapPropertySource("service", mapOf("spring.application.name" to "risk-engine")))
        MetricsDefaults().postProcessEnvironment(env, SpringApplication())
        assertThat(env.getProperty("management.metrics.tags.application")).isEqualTo("risk-engine")
    }

    @Test
    fun `SD-4-12 a service's own setting wins over the default`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(MapPropertySource("service", mapOf(key to "false")))
        MetricsDefaults().postProcessEnvironment(env, SpringApplication())
        assertThat(env.getProperty(key)).isEqualTo("false")
    }
}
