package example.facepal.riskengine.features

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File
import java.time.ZoneId

/**
 * risk-features/1 as ml/features/features.yaml defines it: the names, their order and the caps.
 * Training, the model server and this engine all read the same file (ADR-0023).
 */
data class FeatureSpec(
    val featureSet: String,
    val names: List<String>,
    val zone: ZoneId,
    val historyPayments: Int,
    val historyDays: Long,
    val payeeDays: Long,
    val deviceAgeHours: Double,
) {
    fun index(name: String): Int = names.indexOf(name).also { require(it >= 0) { "no feature $name" } }

    companion object {
        fun load(file: File): FeatureSpec {
            val doc = ObjectMapper(YAMLFactory()).readTree(file)
            val names = doc["features"].map { it["name"].asText() }
            require(names.toSet().size == names.size) { "duplicate feature names in $file" }
            val caps = doc["caps"]
            return FeatureSpec(
                doc["feature_set"].asText(),
                names,
                ZoneId.of(doc["timezone"].asText()),
                caps["history_payments"].asInt(),
                caps["history_days"].asLong(),
                caps["payee_days"].asLong(),
                caps["device_age_hours"].asDouble(),
            )
        }
    }
}
