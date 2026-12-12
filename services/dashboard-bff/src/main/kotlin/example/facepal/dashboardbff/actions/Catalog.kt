package example.facepal.dashboardbff.actions

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus

/** One gateway-v1 call: what an approved action does. [body] is sent byte for byte as signed. */
data class GatewayCall(val operationId: String, val method: String, val path: String, val body: ByteArray?)

/**
 * The dashboard's actions (policy/data.json `actions`) and the gateway-v1 operation each one
 * runs. Parameters are checked here against the contract's request schemas, so a malformed
 * request is refused before anyone is asked to approve it. CatalogTest keeps this table, the
 * policy and contracts/openapi/gateway-v1.yaml in step.
 */
object Catalog {
    private class Spec(
        val operationId: String,
        val method: String,
        val path: (target: String, p: Map<String, Any?>) -> String,
        val params: Map<String, (Any?) -> Boolean> = emptyMap(),
        val required: Set<String> = emptySet(),
        val body: ((target: String, p: Map<String, Any?>, reason: String) -> Any)? = null,
    )

    private val ID = Regex("^[A-Za-z0-9_.:-]{1,80}$")
    private val DECIMAL = Regex("^(0|[1-9][0-9]{0,14})(\\.[0-9]{1,4})?$")
    private val CURRENCY = Regex("^[A-Z]{3}$")
    private val TIMESTAMP = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$")

    private fun text(max: Int): (Any?) -> Boolean = { it is String && it.length <= max }

    private fun oneOf(vararg v: String): (Any?) -> Boolean = { it in v }

    private val anObject: (Any?) -> Boolean = { it is Map<*, *> }

    private fun withNote(p: Map<String, Any?>, vararg pairs: Pair<String, Any?>): Map<String, Any?> =
        (pairs.toMap() + mapOf("note" to p["note"])).filterValues { it != null }

    private val specs: Map<String, Spec> =
        mapOf(
            "send_inquiry" to Spec("sendStatusInquiry", "POST", { t, _ -> "/payments/$t/inquiries" }),
            "resend_merchant_webhook" to Spec("resendMerchantWebhook", "POST", { t, _ -> "/payments/$t/merchant-notifications" }),
            "retry_technical_reject" to
                Spec(
                    "retryTechnicalReject",
                    "POST",
                    { t, _ -> "/payments/$t/retries" },
                    params = mapOf("note" to text(500)),
                    body = { _, p, _ -> withNote(p) },
                ),
            "request_recall" to
                Spec(
                    "requestRecall",
                    "POST",
                    { t, _ -> "/payments/$t/recalls" },
                    params = mapOf("reason_code" to oneOf("DUPL", "FRAD", "TECH", "CUST", "AM09"), "note" to text(500)),
                    required = setOf("reason_code"),
                    body = { _, p, _ -> withNote(p, "reason_code" to p["reason_code"]) },
                ),
            "request_refund" to
                Spec(
                    "createRefundForPayment",
                    "POST",
                    { _, _ -> "/refunds" },
                    params = mapOf(
                        "amount" to { it is String && DECIMAL.matches(it) },
                        "currency" to { it is String && CURRENCY.matches(it) },
                        "note" to text(500),
                    ),
                    required = setOf("amount", "currency"),
                    body = { t, p, _ -> withNote(p, "payment_id" to t, "amount" to p["amount"], "currency" to p["currency"]) },
                ),
            "update_exception" to
                Spec(
                    "updateException",
                    "PATCH",
                    { t, _ -> "/exceptions/$t" },
                    params = mapOf("owner" to { it is String && ID.matches(it) }, "status" to oneOf("IN_PROGRESS", "RESOLVED")),
                    body = { _, p, reason -> exceptionUpdate(p, reason) },
                ),
            "match_reconciliation" to fix("match_reconciliation"),
            "adjust_fee" to fix("adjust_fee"),
            "write_off_exception" to fix("write_off"),
            "decide_hold" to
                Spec(
                    "decideHold",
                    "POST",
                    { t, _ -> "/fraud/holds/$t/decision" },
                    params = mapOf("decision" to oneOf("release", "decline"), "note" to text(500)),
                    required = setOf("decision"),
                    body = { _, p, _ -> withNote(p, "decision" to p["decision"]) },
                ),
            // FC-06 (ADR-0040): the reason is sent as the label's note.
            "label_face_check" to
                Spec(
                    "labelFaceCheck",
                    "POST",
                    { t, _ -> "/face-checks/$t/labels" },
                    params = mapOf("label" to oneOf("genuine", "confirmed_fraud")),
                    required = setOf("label"),
                    body = { _, p, reason -> mapOf("label" to p["label"], "note" to reason) },
                ),
            "block_customer" to
                Spec(
                    "blockCustomer",
                    "POST",
                    { t, _ -> "/customers/$t/blocks" },
                    params = mapOf(
                        "scope" to oneOf("customer", "device"),
                        "device_id" to { it is String && ID.matches(it) },
                        "expires_at" to { it is String && TIMESTAMP.matches(it) },
                    ),
                    required = setOf("scope"),
                    body = { _, p, reason ->
                        mapOf("scope" to p["scope"], "device_id" to p["device_id"], "reason" to reason, "expires_at" to p["expires_at"])
                            .filterValues { it != null }
                    },
                ),
            "unblock_customer" to
                Spec(
                    "unblockCustomer",
                    "DELETE",
                    { t, p -> "/customers/$t/blocks/${p["block_id"]}" },
                    params = mapOf("block_id" to { it is String && ID.matches(it) }),
                    required = setOf("block_id"),
                ),
            "close_case_as_fraud" to
                Spec(
                    "updateFraudCase",
                    "PATCH",
                    { t, _ -> "/fraud/cases/$t" },
                    body = { _, _, reason -> mapOf("status" to "CONFIRMED_FRAUD", "closure_reason" to reason) },
                ),
            "suspend_merchant" to
                Spec("suspendMerchant", "POST", { t, _ ->
                    "/merchants/$t/suspensions"
                }, body = { _, _, reason -> mapOf("reason" to reason) }),
            "change_sdk_settings" to
                Spec(
                    "putSdkSettings",
                    "PUT",
                    { _, _ -> "/sdk/settings" },
                    params = mapOf("settings" to anObject),
                    required = setOf("settings"),
                    body = { _, p, _ -> p["settings"]!! },
                ),
            "change_integration" to
                Spec(
                    "putIntegrationSettings",
                    "PUT",
                    { t, _ -> "/integrations/$t/settings" },
                    params = mapOf("settings" to anObject),
                    required = setOf("settings"),
                    body = { _, p, _ -> p["settings"]!! },
                ),
        )

    private fun exceptionUpdate(p: Map<String, Any?>, reason: String): Map<String, Any?> =
        mapOf("owner" to p["owner"], "status" to p["status"], "reason" to reason).filterValues { it != null }

    /** ADR-0028: fixes that can move money, and write-offs, go through applyExceptionFix with a checker. */
    private fun fix(kind: String) = Spec(
        "applyExceptionFix",
        "POST",
        { t, _ -> "/exceptions/$t/fixes" },
        body = { _, _, reason -> mapOf("fix" to kind, "reason" to reason) },
    )

    /** AD-02: run by the BFF itself in the bank's Keycloak realm (admin/UserRoles, ADR-0031). */
    const val CHANGE_USER_ROLES = "change_user_roles"

    /** Actions the dashboard runs itself rather than through the gateway. */
    val notThroughGateway = setOf(CHANGE_USER_ROLES)

    val actions: Set<String> get() = specs.keys

    fun operationId(action: String): String? = specs[action]?.operationId

    fun required(action: String): Set<String> = specs[action]?.required.orEmpty()

    /** Checks [target] and [params] and builds the call; throws a 400 problem naming what is wrong. */
    fun build(action: String, target: String, params: Map<String, Any?>, reason: String): GatewayCall {
        val spec =
            specs[action] ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "UNKNOWN_ACTION", "unknown action")
        if (!ID.matches(target)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_TARGET", "target must be an ID")
        if (reason.isBlank() ||
            reason.length > 500
        ) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "REASON_REQUIRED", "give a reason of up to 500 characters")
        }
        params.keys.firstOrNull {
            it !in spec.params
        }?.let { throw ApiProblem(HttpStatus.BAD_REQUEST, "UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        spec.required.firstOrNull {
            params[it] == null
        }?.let { throw ApiProblem(HttpStatus.BAD_REQUEST, "MISSING_PARAMETER:$it", "parameter required") }
        params.entries.firstOrNull { (k, v) -> v != null && !spec.params.getValue(k)(v) }?.let {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_PARAMETER:${it.key}", "parameter not valid")
        }
        val body = spec.body?.invoke(target, params, reason)?.let { JSONObjectUtils.toJSONString(asJsonObject(it)).toByteArray() }
        return GatewayCall(spec.operationId, spec.method, spec.path(target, params), body)
    }

    @Suppress("UNCHECKED_CAST")
    private fun asJsonObject(v: Any): Map<String, *> = v as Map<String, *>
}
