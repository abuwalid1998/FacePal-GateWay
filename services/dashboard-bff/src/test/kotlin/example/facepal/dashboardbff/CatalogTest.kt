package example.facepal.dashboardbff

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.policy.Decision
import example.facepal.dashboardbff.policy.OpaPolicy
import example.facepal.dashboardbff.policy.PolicyUser
import example.facepal.kit.ApiProblem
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

    /** operationId -> (method, path, checker header: "required", "optional" or "none") from the contract. */
    @Suppress("UNCHECKED_CAST")
    private val operations: Map<String, Triple<String, String, String>> =
        File(contracts, "openapi/gateway-v1.yaml").reader().use { Yaml().load<Map<String, Any?>>(it) }
            .let { it["paths"] as Map<String, Map<String, Any?>> }
            .flatMap { (path, ops) ->
                ops.filterKeys { it in setOf("get", "post", "put", "patch", "delete") }.map { (method, op) ->
                    op as Map<String, Any?>
                    val params = (op["parameters"] as? List<Map<String, Any?>>).orEmpty().mapNotNull { it["\$ref"] as? String }
                    val checker = when {
                        params.any { it.endsWith("/Checker") } -> "required"
                        params.any { it.endsWith("/CheckerOptional") } -> "optional"
                        else -> "none"
                    }
                    op["operationId"] as String to Triple(method.uppercase(), path, checker)
                }
            }.toMap()

    @Test
    fun `AD-05 every parameter of an action is either kept in the audit log or named as left out`() {
        // A new parameter fails here until somebody decides: free text and customer data are left out.
        val kept =
            setOf(
                "amount", "currency", "reason_code", "owner", "status", "outcome", "kind", "channel", "decision", "label", "scope",
                "device_id", "expires_at", "block_id", "per_payment", "per_day", "closure_reason", "assignee", "case_id", "task_id",
                "proposed_value", "suspension_id", "settings",
            ) + Catalog.rolloutParameters
        assertEquals(kept + Catalog.NOT_AUDITED, Catalog.parameters)
    }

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
                "suspension_id" to "sus_1",
                "reason_code" to "DUPL",
                "amount" to "1.00",
                "currency" to "SAR",
                "decision" to "release",
                "scope" to "customer",
                "label" to "genuine",
                "settings" to mapOf<String, Any>(),
                "closure_reason" to "FF-09",
                "kind" to "note",
                "entries" to listOf<Any>(),
                "proposed_value" to "35",
                "per_payment" to "500.00",
                "per_day" to "2000.00",
                "version" to 0,
                "min_version" to "1.0.0",
                "rollout_percent" to 1,
                "cohorts" to listOf("staff"),
                "kill_switch" to false,
                "channel" to "branch",
            )
            // Parameters whose name another action shares with other values.
            val own = mapOf("open_dispute" to mapOf("kind" to "other"))
            val values = samples + own[action].orEmpty()
            val spec = Catalog.build(action, "id_1", Catalog.required(action).associateWith { values.getValue(it) }, "r")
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
            // ADR-0042: an optional checker header serves operations whose actions differ.
            if (contractChecker != "optional") {
                assertEquals(
                    contractChecker == "required",
                    policyCheckers,
                    "$action ($op): contract checker $contractChecker, policy $policyCheckers",
                )
            }
        }
    }

    private fun refusal(action: String, target: String, p: Map<String, Any?>): String? =
        (runCatching { Catalog.build(action, target, p, "x") }.exceptionOrNull() as? ApiProblem)?.code

    @Test
    fun `FD-06 the case actions share updateFraudCase, and only closing takes a checker`() {
        val closing = Catalog.build("close_case_as_fraud", "fcs_1", mapOf("status" to "CLOSED", "closure_reason" to "GENUINE"), "no fraud")
        assertEquals("""{"status":"CLOSED","closure_reason":"GENUINE","note":"no fraud"}""", String(closing.body!!))
        val fraud = Catalog.build("close_case_as_fraud", "fcs_1", mapOf("closure_reason" to "FF-09"), "confirmed")
        assertEquals("CONFIRMED_FRAUD", JSONObjectUtils.parse(String(fraud.body!!))["status"])
        assertEquals(
            "INVALID_PARAMETERS",
            refusal("close_case_as_fraud", "fcs_1", mapOf("status" to "CLOSED", "closure_reason" to "FF-09")),
        )
        assertEquals("updateFraudCase", Catalog.operationId("reopen_case"))
        assertTrue((policyActions.getValue("update_fraud_case")["checkers"] as List<*>).isEmpty())
        assertEquals("optional", operations.getValue("updateFraudCase").third)
    }

    @Test
    fun `FD-04 FD-05 FD-07 FD-08 the Fraud centre's bodies follow the contract`() {
        val case = Catalog.build(
            "create_fraud_case",
            "pay_1",
            mapOf("payment_ids" to listOf("pay_2", "pay_1"), "alert_ids" to listOf("fa_1")),
            "card testing",
        )
        assertEquals("""{"payment_ids":["pay_1","pay_2"],"alert_ids":["fa_1"],"note":"card testing"}""", String(case.body!!))
        val evidence = mapOf("name" to "cctv.mp4", "reference" to "dms://1", "sha256" to "a".repeat(64))
        val entry = Catalog.build("add_case_entry", "fcs_1", mapOf("kind" to "evidence", "evidence" to evidence), "the CCTV")
        assertEquals("/fraud/cases/fcs_1/entries", entry.path)
        assertEquals("the CCTV", JSONObjectUtils.parse(String(entry.body!!))["text"])
        assertEquals("INVALID_PARAMETERS", refusal("add_case_entry", "fcs_1", mapOf("kind" to "evidence")))
        assertEquals("INVALID_PARAMETERS", refusal("add_case_entry", "fcs_1", mapOf("kind" to "task_done")))
        assertEquals(
            "INVALID_PARAMETER:evidence",
            refusal("add_case_entry", "fcs_1", mapOf("kind" to "evidence", "evidence" to evidence + ("file" to "base64..."))),
            "a reference, never the file",
        )
        assertEquals(
            "INVALID_PARAMETER:parties",
            refusal("add_case_entry", "fcs_1", mapOf("kind" to "link", "parties" to mapOf("accounts" to listOf("acc_1")))),
        )
        val entries = listOf(mapOf("kind" to "device", "value" to "dev_1"))
        assertEquals("PUT", Catalog.build("update_watchlists", "watchlists", mapOf("entries" to entries), "stolen").method)
        assertEquals(
            "INVALID_PARAMETER:entries",
            refusal("update_watchlists", "watchlists", mapOf("entries" to listOf(mapOf("kind" to "account", "value" to "acc_1")))),
            "an account only by its fingerprint",
        )
        fun account(v: String) = Catalog.prepared(
            "sbkb",
            "update_watchlists",
            mapOf(
                "entries" to listOf(mapOf("kind" to "account", "value" to v)),
            ),
        )
        val typed = account("acct_tok_9f2c1e")
        assertEquals("PUT", Catalog.build("update_watchlists", "watchlists", typed, "mule account").method)
        assertFalse(typed.toString().contains("9f2c1e"), "the reference is gone before anything is stored")
        val again = (typed["entries"] as List<*>) + mapOf("kind" to "account", "value" to "acct_tok_9f2c1e")
        assertEquals(typed, Catalog.prepared("sbkb", "update_watchlists", mapOf("entries" to again)), "not listed twice")
        assertEquals(typed, Catalog.prepared("sbkb", "update_watchlists", typed), "a kept fingerprint stays as it is")
        assertEquals("INVALID_PARAMETER:entries", refusal("update_watchlists", "watchlists", account("PS86SBKB000000000000000000002")))
        val rule = Catalog.build("propose_rule_change", "rules.velocity_points", mapOf("proposed_value" to "35"), "card testing wave")
        assertEquals(
            """{"rule_id":"rules.velocity_points","proposed_value":"35","justification":"card testing wave"}""",
            String(rule.body!!),
        )
    }

    @Test
    fun `CU-03 CU-04 CU-06 the Customers bodies follow the contract`() {
        val block = Catalog.build(
            "block_customer",
            "fp_1",
            mapOf(
                "scope" to "device",
                "device_id" to "dev_1",
                "reason_code" to "DEVICE_LOST",
            ),
            "lost",
        )
        assertEquals("""{"scope":"device","device_id":"dev_1","reason_code":"DEVICE_LOST","reason":"lost"}""", String(block.body!!))
        assertEquals("INVALID_PARAMETERS", refusal("block_customer", "fp_1", mapOf("scope" to "device")), "names its device")
        assertEquals("INVALID_PARAMETERS", refusal("block_customer", "fp_1", mapOf("scope" to "customer", "device_id" to "dev_1")))
        assertEquals(
            "INVALID_PARAMETER:reason_code",
            refusal(
                "block_customer",
                "fp_1",
                mapOf(
                    "scope" to "customer",
                    "reason_code" to "BORED",
                ),
            ),
        )
        val limits = Catalog.build(
            "change_customer_limits",
            "fp_1",
            mapOf(
                "per_payment" to "500.00",
                "per_day" to "2000.00",
                "currency" to "ILS",
            ),
            "asked",
        )
        assertEquals("PATCH", limits.method)
        assertEquals("""{"per_payment":"500.00","per_day":"2000.00","currency":"ILS"}""", String(limits.body!!))
        val over = mapOf("per_payment" to "2500.00", "per_day" to "2000.00", "currency" to "ILS")
        assertEquals("INVALID_PARAMETERS", refusal("change_customer_limits", "fp_1", over), "a payment limit above the daily one")
        assertEquals("INVALID_PARAMETERS", refusal("change_customer_limits", "fp_1", over + ("per_payment" to "0.00")))
        assertEquals("INVALID_PARAMETER:per_day", refusal("change_customer_limits", "fp_1", over + ("per_day" to "2000.555")))
        val again = Catalog.build("force_re_enrolment", "fp_1", emptyMap(), "new phone, face changed")
        assertEquals("/customers/fp_1/re-enrolments", again.path)
        assertEquals("""{"reason":"new phone, face changed"}""", String(again.body!!))
    }

    @Test
    fun `EX-08 a dispute is opened with its kind and channel, and resolved with an outcome`() {
        val open = Catalog.build("open_dispute", "pay_1", mapOf("kind" to "unauthorised", "channel" to "call_centre"), "customer called")
        assertEquals("POST", open.method)
        assertEquals("/payments/pay_1/disputes", open.path)
        assertEquals("""{"kind":"unauthorised","channel":"call_centre","note":"customer called"}""", String(open.body!!))
        val card = Catalog.build(
            "open_dispute",
            "pay_1",
            mapOf("kind" to "goods_not_received", "channel" to "written", "scheme_reference" to "CB-2026-0042"),
            "letter",
        )
        assertEquals(
            """{"kind":"goods_not_received","channel":"written","scheme_reference":"CB-2026-0042","note":"letter"}""",
            String(card.body!!),
        )
        assertEquals("MISSING_PARAMETER:channel", refusal("open_dispute", "pay_1", mapOf("kind" to "other")))
        assertEquals("INVALID_PARAMETER:kind", refusal("open_dispute", "pay_1", mapOf("kind" to "angry", "channel" to "branch")))
        val pan = mapOf("kind" to "other", "channel" to "branch", "scheme_reference" to "4111 1111 1111 1111")
        assertEquals("INVALID_PARAMETER:scheme_reference", refusal("open_dispute", "pay_1", pan), "never a card number with spaces")
        val closed = Catalog.build("update_exception", "ex_1", mapOf("status" to "RESOLVED", "outcome" to "refunded"), "merchant refunded")
        assertEquals("""{"status":"RESOLVED","reason":"merchant refunded","outcome":"refunded"}""", String(closed.body!!))
        assertEquals("INVALID_PARAMETER:outcome", refusal("update_exception", "ex_1", mapOf("status" to "RESOLVED", "outcome" to "won")))
        assertEquals(
            "INVALID_PARAMETERS",
            refusal("update_exception", "ex_1", mapOf("owner" to "u1", "outcome" to "refunded")),
            "only on resolving",
        )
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
