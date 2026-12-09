package example.facepal.trustengine.tenants

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import example.facepal.trustengine.TrustProperties
import example.facepal.trustengine.approval.ThresholdSource
import example.facepal.trustengine.approval.Thresholds
import org.slf4j.LoggerFactory
import java.io.File
import java.math.BigDecimal

/** Face check thresholds per bank, from `face_check` in tenants/<id>.yaml. */
object TenantThresholds {
    private val log = LoggerFactory.getLogger(javaClass)

    fun load(dir: String, defaults: TrustProperties.DefaultThresholds): ThresholdSource {
        val fallback = Thresholds(defaults.minMatch, defaults.minLiveness, defaults.minRppg, defaults.maxDeepfake)
        val yaml = ObjectMapper(YAMLFactory())
        val byTenant =
            (File(dir).listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                .map { yaml.readTree(it) }
                .filter { it.hasNonNull("id") }
                .associate { it["id"].asText() to parse(it["face_check"], fallback) }
        log.info("face check thresholds loaded for {} tenants", byTenant.size)
        return ThresholdSource { tenant -> byTenant[tenant] ?: fallback }
    }

    private fun parse(node: JsonNode?, fallback: Thresholds): Thresholds {
        if (node == null || node.isNull) return fallback

        fun score(name: String, default: BigDecimal): BigDecimal {
            val v = node[name] ?: return default
            val d = BigDecimal(v.asText())
            require(d >= BigDecimal.ZERO && d <= BigDecimal.ONE) { "face_check.$name must be between 0 and 1" }
            return d
        }
        return Thresholds(
            score("min_match", fallback.minMatch),
            score("min_liveness", fallback.minLiveness),
            score("min_rppg", fallback.minRppg),
            score("max_deepfake", fallback.maxDeepfake),
        )
    }
}
