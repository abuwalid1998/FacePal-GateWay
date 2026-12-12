package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.policy.Decision
import example.facepal.dashboardbff.policy.OpaPolicy
import example.facepal.dashboardbff.policy.PolicyUser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.yaml.snakeyaml.Yaml
import java.io.File
import java.net.ServerSocket
import java.time.Duration

/** Keeps Catalog, policy/data.json and contracts/openapi/gateway-v1.yaml in step. */
class CatalogTest {
    private val policyDir = File(System.getProperty("dashboard.policyDir") ?: "policy")
    private val contracts = File(System.getProperty("dashboard.contractsDir") ?: "../../contracts")

    @Suppress("UNCHECKED_CAST")
    private val policyActions: Map<String, Map<String, Any?>> =
        (JSONObjectUtils.parse(File(policyDir, "data.json").readText())["facepal"] as Map<String, Any?>)
            .let { it["dashboard_tables"] as Map<String, Any?> }["actions"] as Map<String, Map<String, Any?>>

    /** operationId -> (method, path, has Checker header) from the contract. */
    @Suppress("UNCHECKED_CAST")
    private val operations: Map<String, Triple<String, String, Boolean>> =
        File(contracts, "openapi/gateway-v1.yaml").reader().use { Yaml().load<Map<String, Any?>>(it) }
            .let { it["paths"] as Map<String, Map<String, Any?>> }
            .flatMap { (path, ops) ->
                ops.filterKeys { it in setOf("get", "post", "put", "patch", "delete") }.map { (method, op) ->
                    op as Map<String, Any?>
                    val params = (op["parameters"] as? List<Map<String, Any?>>).orEmpty().mapNotNull { it["\$ref"] as? String }
                    op["operationId"] as String to Triple(method.uppercase(), path, params.any { it.endsWith("/Checker") })
                }
            }.toMap()

    @Test
    fun `every policy action has a gateway operation, or is run by the dashboard itself`() {
        assertEquals(policyActions.keys, Catalog.actions + Catalog.notThroughGateway)
    }

    @Test
    fun `the catalog runs the operation the policy data names`() {
        policyActions.forEach { (action, rule) -> assertEquals(rule["operation"], Catalog.operationId(action), action) }
    }

    @Test
    fun `each operation exists in gateway-v1 with the method and path the catalog uses`() {
        Catalog.actions.forEach { action ->
            val samples = mapOf(
                "block_id" to "blk_1",
                "reason_code" to "DUPL",
                "amount" to "1.00",
                "currency" to "SAR",
                "decision" to "release",
                "scope" to "customer",
                "label" to "genuine",
                "settings" to mapOf<String, Any>(),
            )
            val spec = Catalog.build(action, "id_1", Catalog.required(action).associateWith { samples.getValue(it) }, "r")
            val (method, path, _) = operations[spec.operationId] ?: error("${spec.operationId} is not in gateway-v1")
            assertEquals(method, spec.method, action)
            val pattern = Regex("^" + path.replace(Regex("\\{[^}]+}"), "[^/]+") + "$")
            assertTrue(pattern.matches(spec.path), "$action: ${spec.path} does not match $path")
        }
    }

    @Test
    fun `the contract asks for a checker exactly where the policy names checkers`() {
        Catalog.actions.forEach { action ->
            val op = Catalog.operationId(action)!!
            val contractChecker = operations.getValue(op).third
            val policyCheckers = (policyActions.getValue(action)["checkers"] as List<*>).isNotEmpty()
            assertEquals(contractChecker, policyCheckers, "$action ($op): contract checker $contractChecker, policy $policyCheckers")
        }
    }

    @Test
    fun `money-moving actions all go through a checker`() {
        policyActions.filterValues { it["moves_money"] == true }.forEach { (name, rule) ->
            assertTrue((rule["checkers"] as List<*>).isNotEmpty(), name)
        }
    }

    @Test
    fun `the policy client fails closed when OPA does not answer`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val d: Decision = OpaPolicy(
            "http://127.0.0.1:$closedPort",
            Duration.ofMillis(200),
        ).view(PolicyUser("u", listOf("ADM")), "overview.view")
        assertFalse(d.allow)
        assertEquals("POLICY_UNAVAILABLE", d.reason)
    }
}
