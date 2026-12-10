package example.facepal.riskengine

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.riskengine.features.FeatureSpec
import example.facepal.riskengine.model.ModelAnswer
import java.io.File

object Fixtures {
    val root = File(System.getProperty("facepal.root") ?: "../..")
    val featuresFile = File(root, "ml/features/features.yaml")
    val spec: FeatureSpec by lazy { FeatureSpec.load(featuresFile) }
    val tenantsDir = File(root, "tenants")

    fun golden(): List<JsonNode> = File(root, "ml/features/golden.jsonl").readLines().filter {
        it.isNotBlank()
    }.map { ObjectMapper().readTree(it) }

    /** A model answer whose contributions push the named features up. */
    fun answer(probability: Double, vararg push: Pair<String, Double>, bias: Double = -3.5, version: String = "lgbm-test"): ModelAnswer {
        val c = DoubleArray(spec.names.size + 1)
        push.forEach { (name, v) -> c[spec.index(name)] = v }
        c[spec.names.size] = bias
        return ModelAnswer(version, probability, c, 3)
    }
}
