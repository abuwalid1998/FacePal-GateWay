package example.facepal.dashboardbff.actions

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.common.AccountFingerprint
import example.facepal.common.Secrets
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import java.math.BigDecimal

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
        /** Rules across parameters, checked before anyone is asked to approve. */
        val check: (p: Map<String, Any?>) -> Boolean = { true },
    )

    private val ID = Regex("^[A-Za-z0-9_.:-]{1,80}$")
    private val DECIMAL = Regex("^(0|[1-9][0-9]{0,14})(\\.[0-9]{1,4})?$")
    private val CURRENCY = Regex("^[A-Z]{3}$")
    private val TIMESTAMP = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d{1,9})?Z$")

    private fun text(max: Int): (Any?) -> Boolean = { it is String && it.length <= max }

    private fun oneOf(vararg v: String): (Any?) -> Boolean = { it in v }

    private val SETTING = Regex("^[a-z][a-z0-9_]{1,39}$")

    /**
     * IN-06 (ADR-0077): names to short values, and nothing that looks like a secret: a proposal is
     * stored and shown to its checker before its owner ever sees it.
     */
    private val someSettings: (Any?) -> Boolean = { m ->
        m is Map<*, *> &&
            m.size <= 40 &&
            m.all { (k, v) ->
                k is String && SETTING.matches(k) && v is String && v.length <= 200 && !Secrets.looksLikeOne(v)
            }
    }

    private val VERSION = Regex("^[0-9]+\\.[0-9]+\\.[0-9]+$")
    private val COHORT = Regex("^[a-z][a-z0-9_]{1,19}$")

    /** A whole number as the request (Int) or the stored action (Long) carries it. */
    private fun whole(v: Any?): Long? = if (v is Int || v is Long) (v as Number).toLong() else null

    private val aVersion: (Any?) -> Boolean = { whole(it)?.let { n -> n in 0..Int.MAX_VALUE } == true }

    /** ADR-0060: the parameters of a rollout change, as contracts/sdk-settings.schema.json allows them. */
    private val ROLLOUT: Map<String, (Any?) -> Boolean> =
        mapOf(
            "version" to aVersion,
            "min_version" to { it is String && VERSION.matches(it) },
            "rollout_percent" to { whole(it)?.let { n -> n in 0..100 } == true },
            "cohorts" to { v -> v is List<*> && v.size <= 8 && v.toSet().size == v.size && v.all { it is String && COHORT.matches(it) } },
            "kill_switch" to { it is Boolean },
        )

    /** The card scheme's case number (gateway-v1 DisputeOpen), never a card number. */
    private val SCHEME_REFERENCE = Regex("^[A-Za-z0-9-]{1,40}$")
    private val DISPUTE_OUTCOMES = arrayOf("recalled", "refunded", "chargeback", "not_upheld", "withdrawn")

    private val AMOUNT = Regex("^(0|[1-9][0-9]{0,14})(\\.[0-9]{1,2})?$")
    private val SHA256 = Regex("^[0-9a-f]{64}$")

    private fun ids(max: Int): (Any?) -> Boolean = { v -> v is List<*> && v.size in 1..max && v.all { it is String && ID.matches(it) } }

    /** FraudCaseParties: FPIDs, devices and merchants; never a name or an account. */
    private val parties: (Any?) -> Boolean = { v ->
        v is Map<*, *> && v.isNotEmpty() && v.all { (k, list) -> k in setOf("fpids", "device_ids", "merchant_ids") && ids(500)(list) }
    }

    /** EvidenceReference (ADR-0041): a name, the bank's own document reference and a SHA-256, never the file. */
    private val evidence: (Any?) -> Boolean = { v ->
        v is Map<*, *> &&
            v.keys == setOf("name", "reference", "sha256") &&
            text(120)(v["name"]) &&
            text(200)(v["reference"]) &&
            (v["sha256"] as? String)?.let(SHA256::matches) == true
    }

    private val watchlistEntries: (Any?) -> Boolean = { v ->
        v is List<*> &&
            v.size <= 5000 &&
            v.all { e ->
                e is Map<*, *> &&
                    e.keys.all { it in setOf("kind", "value", "expires_at", "reason") } &&
                    e["kind"] in setOf("device", "fpid", "merchant", "account") &&
                    (e["value"] as? String)?.let(if (e["kind"] == "account") AccountFingerprint::isOne else ID::matches) == true &&
                    (e["expires_at"] == null || (e["expires_at"] as? String)?.let(TIMESTAMP::matches) == true) &&
                    (e["reason"] == null || text(200)(e["reason"]))
            }
    }

    private val FRAUD_REASONS = (1..9).map { "FF-0$it" }.toSet() + setOf("ACCOUNT_TAKEOVER", "SOCIAL_ENGINEERING", "OTHER")
    private val CLOSING_REASONS = setOf("GENUINE", "INSUFFICIENT_EVIDENCE", "DUPLICATE", "OTHER")

    /** CU-03 BlockReasonCode (ADR-0043). */
    private val BLOCK_REASONS = setOf("FRAUD_SUSPECTED", "CUSTOMER_REQUEST", "DEVICE_LOST", "DEVICE_COMPROMISED", "COMPLIANCE", "OTHER")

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
                    params = mapOf(
                        "owner" to { it is String && ID.matches(it) },
                        "status" to oneOf("IN_PROGRESS", "RESOLVED"),
                        "outcome" to oneOf(*DISPUTE_OUTCOMES),
                    ),
                    body = { _, p, reason -> exceptionUpdate(p, reason) },
                    // ADR-0063: an outcome closes a dispute, so it goes only with RESOLVED.
                    check = { p -> p["outcome"] == null || p["status"] == "RESOLVED" },
                ),
            // EX-08 (ADR-0063): one person opens the case; the action's reason is its note.
            "open_dispute" to
                Spec(
                    "openDispute",
                    "POST",
                    { t, _ -> "/payments/$t/disputes" },
                    params = mapOf(
                        "kind" to oneOf("unauthorised", "goods_not_received", "other"),
                        "channel" to oneOf("call_centre", "branch", "bank_app", "written"),
                        "scheme_reference" to { it is String && SCHEME_REFERENCE.matches(it) },
                    ),
                    required = setOf("kind", "channel"),
                    body = { _, p, reason ->
                        mapOf(
                            "kind" to p["kind"],
                            "channel" to p["channel"],
                            "scheme_reference" to p["scheme_reference"],
                            "note" to reason,
                        ).filterValues { it != null }
                    },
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
                        "reason_code" to oneOf(*BLOCK_REASONS.toTypedArray()),
                        "expires_at" to { it is String && TIMESTAMP.matches(it) },
                    ),
                    required = setOf("scope"),
                    body = { _, p, reason ->
                        mapOf(
                            "scope" to p["scope"],
                            "device_id" to p["device_id"],
                            "reason_code" to p["reason_code"],
                            "reason" to reason,
                            "expires_at" to p["expires_at"],
                        ).filterValues { it != null }
                    },
                    // CU-03: a device block names its device; a customer block names none.
                    check = { p -> (p["scope"] == "device") == (p["device_id"] != null) },
                ),
            "unblock_customer" to
                Spec(
                    "unblockCustomer",
                    "DELETE",
                    { t, p -> "/customers/$t/blocks/${p["block_id"]}" },
                    params = mapOf("block_id" to { it is String && ID.matches(it) }),
                    required = setOf("block_id"),
                ),
            // CU-04, ADR-0043: FRA makes, FRM checks; the vault refuses a limit above the ceiling.
            "change_customer_limits" to
                Spec(
                    "changeCustomerLimits",
                    "PATCH",
                    { t, _ -> "/customers/$t/limits" },
                    params = mapOf(
                        "per_payment" to { it is String && AMOUNT.matches(it) },
                        "per_day" to { it is String && AMOUNT.matches(it) },
                        "currency" to { it is String && CURRENCY.matches(it) },
                    ),
                    required = setOf("per_payment", "per_day", "currency"),
                    body = { _, p, _ -> mapOf("per_payment" to p["per_payment"], "per_day" to p["per_day"], "currency" to p["currency"]) },
                    check = { p ->
                        val each = BigDecimal(p["per_payment"] as String)
                        each.signum() > 0 && each <= BigDecimal(p["per_day"] as String)
                    },
                ),
            // CU-06, ADR-0043: the next payment attempt starts enrolment in the app.
            "force_re_enrolment" to
                Spec(
                    "forceReEnrolment",
                    "POST",
                    { t, _ -> "/customers/$t/re-enrolments" },
                    body = { _, _, reason -> mapOf("reason" to reason) },
                ),
            // FD-06, ADR-0042: closing either way takes a reason code and an FRM or CMP checker.
            "close_case_as_fraud" to
                Spec(
                    "updateFraudCase",
                    "PATCH",
                    { t, _ -> "/fraud/cases/$t" },
                    params = mapOf(
                        "status" to oneOf("CONFIRMED_FRAUD", "CLOSED"),
                        "closure_reason" to oneOf(*(FRAUD_REASONS + CLOSING_REASONS).toTypedArray()),
                    ),
                    required = setOf("closure_reason"),
                    body = { _, p, reason ->
                        mapOf("status" to (p["status"] ?: "CONFIRMED_FRAUD"), "closure_reason" to p["closure_reason"], "note" to reason)
                    },
                    check = { p -> p["closure_reason"] in (if (p["status"] == "CLOSED") CLOSING_REASONS else FRAUD_REASONS) },
                ),
            // The Fraud centre's own actions (ADR-0041); the reason travels as the note.
            "update_fraud_alert" to
                Spec(
                    "updateFraudAlert",
                    "PATCH",
                    { t, _ -> "/fraud/alerts/$t" },
                    params = mapOf(
                        "status" to oneOf("IN_REVIEW", "ESCALATED", "CLOSED_FRAUD", "CLOSED_GENUINE"),
                        "assignee" to { it is String && ID.matches(it) },
                        "case_id" to { it is String && ID.matches(it) },
                    ),
                    body = { _, p, reason ->
                        mapOf("status" to p["status"], "assignee" to p["assignee"], "case_id" to p["case_id"], "note" to reason)
                            .filterValues { it != null }
                    },
                ),
            // The target is the payment the case starts from.
            "create_fraud_case" to
                Spec(
                    "createFraudCase",
                    "POST",
                    { _, _ -> "/fraud/cases" },
                    params = mapOf("payment_ids" to ids(499), "alert_ids" to ids(50), "title" to text(120)),
                    body = { t, p, reason ->
                        mapOf(
                            "payment_ids" to (listOf(t) + (p["payment_ids"] as List<*>? ?: emptyList<Any>())).distinct(),
                            "alert_ids" to p["alert_ids"],
                            "title" to p["title"],
                            "note" to reason,
                        ).filterValues { it != null }
                    },
                ),
            "update_fraud_case" to
                Spec(
                    "updateFraudCase",
                    "PATCH",
                    { t, _ -> "/fraud/cases/$t" },
                    params = mapOf("status" to oneOf("INVESTIGATING")),
                    body = { _, p, reason -> mapOf("status" to p["status"], "note" to reason).filterValues { it != null } },
                ),
            "reopen_case" to
                Spec(
                    "updateFraudCase",
                    "PATCH",
                    { t, _ -> "/fraud/cases/$t" },
                    body = { _, _, reason -> mapOf("status" to "INVESTIGATING", "note" to reason) },
                ),
            // A note's or a task's text is the reason.
            "add_case_entry" to
                Spec(
                    "addFraudCaseEntry",
                    "POST",
                    { t, _ -> "/fraud/cases/$t/entries" },
                    params = mapOf(
                        "kind" to oneOf("note", "task", "task_done", "evidence", "link"),
                        "task_id" to { it is String && ID.matches(it) },
                        "evidence" to evidence,
                        "payment_ids" to ids(500),
                        "parties" to parties,
                    ),
                    required = setOf("kind"),
                    body = { _, p, reason ->
                        mapOf(
                            "kind" to p["kind"],
                            "text" to reason,
                            "task_id" to p["task_id"],
                            "evidence" to p["evidence"],
                            "payment_ids" to p["payment_ids"],
                            "parties" to p["parties"],
                        ).filterValues { it != null }
                    },
                    check = { p ->
                        when (p["kind"]) {
                            "task_done" -> p["task_id"] != null
                            "evidence" -> p["evidence"] != null
                            "link" -> p["payment_ids"] != null || p["parties"] != null
                            else -> true
                        }
                    },
                ),
            "refer_case_to_compliance" to
                Spec("referFraudCase", "POST", { t, _ -> "/fraud/cases/$t/referrals" }, body = { _, _, reason -> mapOf("note" to reason) }),
            // The whole list, as the bank wants it to be (FD-07).
            "update_watchlists" to
                Spec(
                    "putWatchlists",
                    "PUT",
                    { _, _ -> "/fraud/watchlists" },
                    params = mapOf("entries" to watchlistEntries),
                    required = setOf("entries"),
                    body = { _, p, _ -> mapOf("entries" to p["entries"]) },
                ),
            // FD-08: the target is the rule; the fraud manager approves before it is sent.
            "propose_rule_change" to
                Spec(
                    "proposeRuleChange",
                    "POST",
                    { _, _ -> "/fraud/rules/proposals" },
                    params = mapOf(
                        "proposed_value" to { it is String && AMOUNT.matches(it) },
                        "currency" to { it is String && CURRENCY.matches(it) },
                    ),
                    required = setOf("proposed_value"),
                    body = { t, p, reason ->
                        mapOf(
                            "rule_id" to t,
                            "proposed_value" to p["proposed_value"],
                            "currency" to p["currency"],
                            "justification" to reason,
                        )
                            .filterValues { it != null }
                    },
                ),
            // ME-03, ADR-0044: FRA or CMP makes, FRM checks, both ways.
            "suspend_merchant" to
                Spec("suspendMerchant", "POST", { t, _ ->
                    "/merchants/$t/suspensions"
                }, body = { _, _, reason -> mapOf("reason" to reason) }),
            "reinstate_merchant" to
                Spec(
                    "reinstateMerchant",
                    "DELETE",
                    { t, p -> "/merchants/$t/suspensions/${p["suspension_id"]}" },
                    params = mapOf("suspension_id" to { it is String && ID.matches(it) }),
                    required = setOf("suspension_id"),
                ),
            // ADR-0060: the rollout only (share, cohorts, the bank's kill switch), from the version
            // the engineer saw; the minimum version is sent unchanged so the owner can check it.
            "change_sdk_settings" to
                Spec(
                    "putSdkSettings",
                    "PUT",
                    { _, _ -> "/sdk/settings" },
                    params = ROLLOUT,
                    required = ROLLOUT.keys,
                    body = { _, p, _ -> ROLLOUT.keys.associateWith { k -> whole(p[k])?.toInt() ?: p[k] } },
                ),
            "change_integration" to
                Spec(
                    "putIntegrationSettings",
                    "PUT",
                    { t, _ -> "/integrations/$t/settings" },
                    // From the version the engineer saw, so a late approval cannot undo a newer change.
                    params = mapOf("version" to aVersion, "settings" to someSettings),
                    required = setOf("version", "settings"),
                    body = { t, p, _ -> mapOf("service" to t, "version" to whole(p["version"])!!.toInt(), "settings" to p["settings"]) },
                ),
        )

    private fun exceptionUpdate(p: Map<String, Any?>, reason: String): Map<String, Any?> =
        mapOf("owner" to p["owner"], "status" to p["status"], "reason" to reason, "outcome" to p["outcome"]).filterValues { it != null }

    /** ADR-0028: fixes that can move money, and write-offs, go through applyExceptionFix with a checker. */
    private fun fix(kind: String) = Spec(
        "applyExceptionFix",
        "POST",
        { t, _ -> "/exceptions/$t/fixes" },
        body = { _, _, reason -> mapOf("fix" to kind, "reason" to reason) },
    )

    /** AD-02: run by the BFF itself in the bank's Keycloak realm (admin/UserRoles, ADR-0031). */
    const val CHANGE_USER_ROLES = "change_user_roles"

    /** AD-02, AD-03, AD-07 and IN-08: run by the BFF itself (admin/, ADR-0045). */
    const val DISABLE_USER = "disable_user"
    const val ENABLE_USER = "enable_user"
    const val CHANGE_CUSTOM_ROLE = "change_custom_role"
    const val CHANGE_BANK_SETTINGS = "change_bank_settings"
    const val PUT_BANK_CALENDAR = "putBankCalendar"
    const val SCHEDULE_MAINTENANCE = "schedule_maintenance"
    const val CANCEL_MAINTENANCE = "cancel_maintenance"

    /** TX-08 and BR-11, ADR-0080: a file above the bank's row limit. */
    const val EXPORT_DATA = "export_data"

    /** EX-08, ADR-0063: a customer dispute opened from the payment's detail. */
    const val OPEN_DISPUTE = "open_dispute"

    /** IN-04, ADR-0077: a connection's settings, on the same page. */
    const val CHANGE_INTEGRATION = "change_integration"

    /** IN-04, ADR-0060: a rollout change on the Integrations page. */
    const val CHANGE_SDK_SETTINGS = "change_sdk_settings"

    /** NT-02: the routes to the bank's email, SMS and chat relay (notify/, ADR-0046). */
    const val CHANGE_NOTIFICATION_ROUTES = "change_notification_routes"

    /** Actions whose target is a dashboard user: never your own account, as maker or checker. */
    val userActions = setOf(CHANGE_USER_ROLES, DISABLE_USER, ENABLE_USER)

    /** Actions the dashboard runs itself rather than through the gateway. */
    val notThroughGateway =
        setOf(
            EXPORT_DATA,
            CHANGE_USER_ROLES,
            DISABLE_USER,
            ENABLE_USER,
            CHANGE_CUSTOM_ROLE,
            CHANGE_BANK_SETTINGS,
            SCHEDULE_MAINTENANCE,
            CANCEL_MAINTENANCE,
            CHANGE_NOTIFICATION_ROUTES,
        )

    /** The gateway operation one of the dashboard's own actions also runs (ADR-0070: the calendar in the settings). */
    private val alsoRuns = mapOf(CHANGE_BANK_SETTINGS to PUT_BANK_CALENDAR)

    val actions: Set<String> get() = specs.keys

    val rolloutParameters: Set<String> get() = ROLLOUT.keys
    val parameters: Set<String> get() = specs.values.flatMap { it.params.keys }.toSet()

    /** AD-05 (ADR-0071): the values of a proposal the audit log keeps. */
    fun audited(params: Map<String, Any?>): Map<String, Any?> = params.filterKeys { it !in NOT_AUDITED }

    /** Free text, references a person typed and long lists: they stay with the action and its owner. */
    val NOT_AUDITED = setOf("note", "title", "evidence", "parties", "entries", "payment_ids", "alert_ids", "scheme_reference")

    /**
     * FD-07 (ADR-0079): an account reference an analyst typed becomes its fingerprint before the
     * proposal is checked, stored or shown; one already on the list is not added twice. An IBAN or a
     * card number is left as it is, and refused.
     */
    fun prepared(tenant: String, action: String, params: Map<String, Any?>): Map<String, Any?> {
        val entries = params["entries"] as? List<*>
        if (action != "update_watchlists" || entries == null) return params
        val kept = entries.mapNotNull { e -> (e as? Map<*, *>)?.get("value") }.toSet()
        return params + (
            "entries" to entries.mapNotNull { e ->
                val value = (e as? Map<*, *>)?.get("value") as? String
                if (value == null || e["kind"] != "account" || AccountFingerprint.isOne(value) || !AccountFingerprint.isReference(value)) {
                    e
                } else {
                    AccountFingerprint.of(tenant, value).takeIf { it !in kept }?.let { e + ("value" to it) }
                }
            }
            )
    }

    fun operationId(action: String): String? = specs[action]?.operationId ?: alsoRuns[action]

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
        if (!spec.check(params)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_PARAMETERS", "the parameters do not go together")
        val body = spec.body?.invoke(target, params, reason)?.let { JSONObjectUtils.toJSONString(asJsonObject(it)).toByteArray() }
        return GatewayCall(spec.operationId, spec.method, spec.path(target, params), body)
    }

    @Suppress("UNCHECKED_CAST")
    private fun asJsonObject(v: Any): Map<String, *> = v as Map<String, *>
}
