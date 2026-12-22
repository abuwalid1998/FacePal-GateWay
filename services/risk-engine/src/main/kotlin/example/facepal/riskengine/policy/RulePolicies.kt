package example.facepal.riskengine.policy

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import org.springframework.jdbc.core.simple.JdbcClient
import java.io.File
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * Each bank's effective risk settings: its tenant file's `risk` block with the rule changes its
 * fraud manager approved (FD-08, ADR-0041) laid over it, checked by [TenantPolicies.parse] so an
 * override can never be looser than FacePal allows. Cached for [ttl]; a change on this pod is
 * seen at once, on the others within [ttl].
 */
class RulePolicies(
    private val files: Map<String, TenantFile>,
    private val jdbc: JdbcClient,
    private val clock: Clock,
    private val ttl: Duration = Duration.ofSeconds(5),
) {
    /**
     * [decisions] are FacePal's answers to model-level proposals (`rule_decisions`, ADR-0079):
     * proposal ID to approved (true) or rejected.
     */
    data class TenantFile(val risk: JsonNode?, val faceCheck: JsonNode?, val decisions: Map<String, Boolean> = emptyMap())

    private data class Cached(val policy: RiskPolicy, val at: Instant)

    private val cache = ConcurrentHashMap<String, Cached>()

    fun of(tenant: String): RiskPolicy? {
        if (tenant !in files) return null
        val now = clock.instant()
        cache[tenant]?.takeIf { Duration.between(it.at, now) < ttl }?.let { return it.policy }
        return effective(tenant, overrides(tenant)).also { cache[tenant] = Cached(it, now) }
    }

    fun overrides(tenant: String): Map<String, String> = jdbc
        .sql("SELECT rule_id, value FROM fraud_rule_overrides WHERE tenant_id = :t")
        .param("t", tenant)
        .query { rs, _ -> rs.getString(1) to rs.getString(2) }
        .list()
        .toMap()

    /** The settings with these overrides; throws [PolicyError] when one is outside FacePal's limits. */
    fun effective(tenant: String, overrides: Map<String, String>): RiskPolicy {
        val file = files[tenant] ?: throw PolicyError("$tenant: no such bank")
        val node = file.risk?.takeIf { it.isObject }?.deepCopy<ObjectNode>() ?: JsonNodeFactory.instance.objectNode()
        for ((path, value) in overrides) set(node, path, value)
        return TenantPolicies.parse(tenant, node, file.faceCheck)
    }

    /** FacePal's answers in every bank's file: bank to proposal ID to approved. */
    fun decisions(): Map<String, Map<String, Boolean>> = files.mapValues { it.value.decisions }.filterValues { it.isNotEmpty() }

    fun forget(tenant: String) {
        cache.remove(tenant)
    }

    private fun set(root: ObjectNode, path: String, value: String) {
        val keys = path.split('.')
        val parent = keys.dropLast(1).fold(root) { n, k -> (n.get(k) as? ObjectNode) ?: n.putObject(k) }
        // Amounts stay decimal strings, as in the tenant file; every other setting is a whole number.
        if (keys.first() == "limits") {
            parent.put(keys.last(), value)
        } else {
            parent.put(keys.last(), BigDecimal(value).intValueExact())
        }
    }

    companion object {
        fun load(dir: File): Map<String, TenantFile> {
            val yaml = ObjectMapper(YAMLFactory())
            return (dir.listFiles { f -> f.name.endsWith(".yaml") } ?: emptyArray())
                .map { yaml.readTree(it) }
                .filter { it.hasNonNull("id") }
                .associate {
                    it["id"].asText() to
                        TenantFile(it["risk"], it["face_check"], decisions(it["id"].asText(), it["rule_decisions"]))
                }
        }

        private fun decisions(tenant: String, n: JsonNode?): Map<String, Boolean> = n.orEmpty().associate { d ->
            val id = d.path("proposal").textValue() ?: throw PolicyError("$tenant: a rule decision names its proposal")
            val approved = when (d.path("decision").textValue()) {
                "approved" -> true
                "rejected" -> false
                else -> throw PolicyError("$tenant: a rule decision is approved or rejected")
            }
            id to approved
        }

        private fun JsonNode?.orEmpty(): List<JsonNode> = this?.toList() ?: emptyList()
    }
}
