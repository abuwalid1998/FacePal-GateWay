package example.facepal.dashboardbff.reads

import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.admin.Maintenance
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Decision
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reports.ExportApprovals
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component

/**
 * The dashboard's reads (ADR-0026, ADR-0027). For each: the policy decides first (fail closed),
 * the gateway is asked with an allow-listed query only, and the answer is rebuilt from an
 * allow-list of fields, masked for the user's roles. A field the gateway adds never reaches the
 * browser until it is named here.
 */
@Component
class Reads(
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val gateway: GatewayClient,
    private val audit: AuditLog,
    private val health: GatewayHealth,
    private val maintenance: Maintenance,
) {
    fun stats(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "overview.view")
        val body = ask("/stats", pick(query, STATS_QUERY))
        return keep(body, setOf("period", "totals", "series"))
    }

    /** [extra] carries what the BFF itself adds, such as a customer's device IDs (CU-05). */
    fun search(s: Session, query: Map<String, String?>, extra: List<Pair<String, String>> = emptyList()): Map<String, Any?> {
        val page = page(s, query, extra)
        if (page["masked"] == false) audit.append(s.tenant, s.userId, s.roles, "payments.search", "payments", "OK", unmasked = true)
        return page + ("may_export" to policy.view(customRoles.user(s), ExportApprovals.PERMISSION).allow)
    }

    /** One page of the list as [s] may see it; whoever shows it to a person writes the audit entry. */
    fun page(s: Session, query: Map<String, String?>, extra: List<Pair<String, String>> = emptyList()): Map<String, Any?> {
        val d = allowed(s, "transactions.view")
        // TX-01: the engine knows payments and devices, the FPID vault whose devices they are.
        val fpid = query["q"]?.trim()?.takeIf { extra.isEmpty() && FPID.matches(it) }
        val devices = fpid?.let { devicesOf(it) } ?: extra
        val body =
            if (fpid != null && devices.isEmpty()) {
                emptyMap()
            } else {
                ask("/payments", pick(if (fpid == null) query else query - "q", SEARCH_QUERY) + devices)
            }
        return mapOf(
            "items" to items(body).map { shape(it, SUMMARY, d) },
            "next_cursor" to body["next_cursor"],
            "masked" to d.masked,
        )
    }

    private fun devicesOf(fpid: String): List<Pair<String, String>> {
        val customer =
            try {
                ask("/customers/$fpid", emptyList())
            } catch (e: ApiProblem) {
                if (e.status == HttpStatus.NOT_FOUND) return emptyList()
                throw e
            }
        return CustomerReads.deviceIds(customer).map { "device_id" to it }
    }

    /** The payment is there, or the gateway's own refusal. */
    fun exists(id: String) {
        checkId(id)
        ask("/payments/$id", emptyList())
    }

    fun detail(s: Session, id: String): Map<String, Any?> {
        checkId(id)
        val d = allowed(s, "transactions.view")
        val body = ask("/payments/$id", emptyList())
        audit.append(s.tenant, s.userId, s.roles, "payment.view", id, "OK", unmasked = !d.masked)
        // EX-08 (ADR-0063): a dispute is opened on a payment that took the customer's money.
        val offered =
            if (body["status"] in
                DISPUTABLE
            ) {
                listOf(Catalog.OPEN_DISPUTE).filter { policy.act(customRoles.user(s), it).allow }
            } else {
                emptyList()
            }
        // RS-06, RS-07 (ADR-0047): the linked recalls and refunds, rebuilt member by member.
        return shape(body, DETAIL, d) +
            mapOf(
                "recalls" to objects(body["recalls"]).map { keep(it, RECALL) },
                "refunds" to objects(body["refunds"]).map { r -> keep(r, REFUND).filterValues { it !is Number } },
                "masked" to d.masked,
                "allowed_actions" to offered,
            )
    }

    private fun objects(v: Any?): List<Map<String, Any?>> =
        (v as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { m -> m.entries.associate { it.key.toString() to it.value } }

    fun journey(s: Session, id: String, query: Map<String, String?>): Map<String, Any?> {
        checkId(id)
        allowed(s, "journey.view")
        val body = ask("/payments/$id/journey", pick(query, PAGE_QUERY))
        return mapOf("items" to items(body).map { keep(it, JOURNEY) }, "next_cursor" to body["next_cursor"])
    }

    /**
     * RS-02, RS-03: the exceptions queue, each item with the fixes its type allows that this
     * user's roles may start (asked of the policy, so a fix the policy refuses never shows).
     */
    fun exceptions(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "payment.inquiry")
        val body = ask("/exceptions", pick(query, EXCEPTION_QUERY))
        val user = customRoles.user(s)
        val may = (FIXES.values.flatten() + EVERY_TYPE).toSet().associateWith { policy.act(user, it).allow }
        return mapOf(
            "items" to
                items(body).map { row ->
                    val history = (row["history"] as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>().map { keep(it, CHANGE) }
                    val fixes = (FIXES[row["type"]].orEmpty() + EVERY_TYPE).filter { may[it] == true }
                    val dispute = objects(listOf(row["dispute"])).firstOrNull()?.let { d -> keep(d, DISPUTE).filterValues { it is String } }
                    keep(row, EXCEPTION) + mapOf("history" to history, "allowed_actions" to fixes) +
                        (if (dispute != null) mapOf("dispute" to dispute) else emptyMap())
                },
            "next_cursor" to body["next_cursor"],
        )
    }

    /**
     * IN-01 (ADR-0029): the gateway as this BFF measures it, then what the cell measured (iBURAQ,
     * the bank connector). The page still answers when the gateway does not: the gateway shows
     * Down and the rest is absent, with `reported: false`. A service inside a maintenance window
     * (IN-08, ADR-0045) carries `maintenance` beside its measured state, and nothing is raised for it.
     */
    fun integrations(s: Session): Map<String, Any?> {
        allowed(s, "integrations.status")
        val r = gateway.read("/integrations/status", emptyList())
        val reported = r.status != null && r.status in 200..299
        val cell =
            if (reported) {
                items(r.body.orEmpty()).filter {
                    SERVICE.matches(it["service"] as? String ?: "") && it["service"] != "gateway"
                }.map { keep(it, INTEGRATION) }
            } else {
                emptyList()
            }
        val windows = maintenance.active(s.tenant)
        val items = (listOf(health.status()) + cell).map { item ->
            val w = windows[item["service"]] ?: return@map item
            item + ("maintenance" to mapOf("id" to w.id, "ends_at" to w.endsAt.toString()))
        }
        return mapOf("items" to items, "reported" to reported)
    }

    /**
     * IN-04 to IN-06 (ADR-0077): a connection's settings with the fields a form may offer. What an
     * engineer may do is in `allowed_actions`; the settings hold references, never a secret.
     */
    fun integrationSettings(s: Session, service: String): Map<String, Any?> {
        settingsOf(s, service)
        val body = ask("/integrations/$service/settings", emptyList())
        val fields = objects(body["fields"]).map { keep(it, SETTING_FIELD) + ("options" to it["options"]) }.map { f ->
            f.filterValues {
                it !=
                    null
            }
        }
        val offered = listOf(Catalog.CHANGE_INTEGRATION).filter { policy.act(customRoles.user(s), it).allow }
        return settingsVersion(body) +
            mapOf("service" to service, "fields" to fields, "testable" to body["testable"], "allowed_actions" to offered)
    }

    /** IN-05: every approved version, newest first. */
    fun integrationSettingsHistory(s: Session, service: String, query: Map<String, String?>): Map<String, Any?> {
        settingsOf(s, service)
        val body = ask("/integrations/$service/settings/history", pick(query, PAGE_QUERY))
        return mapOf("items" to items(body).map { settingsVersion(it) }, "next_cursor" to body["next_cursor"])
    }

    /** IN-04's test-connection button, for whoever may change the settings; audited, because it calls the bank. */
    fun integrationConnection(s: Session, service: String): Map<String, Any?> {
        settingsOf(s, service)
        if (!policy.act(customRoles.user(s), Catalog.CHANGE_INTEGRATION).allow) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_PERMITTED", "Not permitted")
        }
        val body = ask("/integrations/$service/connection", emptyList())
        audit.append(s.tenant, s.userId, s.roles, "integration.tested", service, if (body["ok"] == true) "OK" else "FAILED")
        return keep(body, CONNECTION)
    }

    private fun settingsOf(s: Session, service: String) {
        if (!SERVICE.matches(service)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_ID", "not a service")
        allowed(s, if (service == "gateway") "integrations.gateway" else "integrations.pma")
    }

    private fun settingsVersion(v: Map<String, Any?>): Map<String, Any?> = keep(v, SETTINGS_VERSION) +
        ("settings" to (v["settings"] as? Map<*, *>).orEmpty().filterValues { it is String })

    /**
     * IN-09, ADR-0059: the SDK rollout the bank's app is signed (minimum version, rollout share,
     * cohorts such as staff, kill switch, fallback and face-check thresholds as decimal strings),
     * for the roles the BRD gives Mobile SDK settings. The listed fields only; nothing secret.
     */
    fun sdkSettings(s: Session): Map<String, Any?> {
        allowed(s, "integrations.sdk")
        val body = ask("/sdk/settings", emptyList())
        val kept = keep(body, SDK)
        val face = (body["face_check"] as? Map<*, *>)?.entries?.filter { it.key in SDK_FACE_CHECK }?.associate {
            it.key.toString() to
                it.value
        }
        // ADR-0060: the engineer may propose a rollout change; a fraud manager approves it.
        val offered = listOf(Catalog.CHANGE_SDK_SETTINGS).filter { policy.act(customRoles.user(s), it).allow }
        val shown = if (face == null) kept - "face_check" else kept + ("face_check" to face)
        return shown + ("allowed_actions" to offered)
    }

    /**
     * IN-05, ADR-0061: the rollout's versions newest first, with who made and approved each, and
     * last version 0, the tenant file's values. The same people who see the rollout see this.
     */
    fun sdkHistory(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "integrations.sdk")
        val body = ask("/sdk/settings/history", pick(query, PAGE_QUERY))
        return mapOf("items" to items(body).map { keep(it, SDK_VERSION) }, "next_cursor" to body["next_cursor"])
    }

    /**
     * IN-09, ADR-0062: how many of the bank's phones hold each rollout version, and each SDK
     * version, over the last 30 days. Counts only; the same people who see the rollout see this.
     */
    fun sdkDevices(s: Session): Map<String, Any?> {
        allowed(s, "integrations.sdk")
        val body = ask("/sdk/devices/summary", emptyList())

        @Suppress("UNCHECKED_CAST")
        fun rows(key: String, fields: Set<String>) =
            (body[key] as? List<Any?>).orEmpty().filterIsInstance<Map<String, Any?>>().map { keep(it, fields) }
        return keep(body, SDK_DEVICES) +
            mapOf(
                "by_settings_version" to rows("by_settings_version", setOf("version", "devices")),
                "by_sdk_version" to rows("by_sdk_version", setOf("sdk_version", "devices")),
            )
    }

    /**
     * ADR-0037: the bank's reconciliation runs, newest first, and one run's breaks, for the people
     * who work the exceptions queue (EX-07 comes from a break). IDs, dates, kinds and counts.
     */
    fun reconciliationRuns(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "payment.inquiry")
        val body = ask("/reconciliation/runs", pick(query, PAGE_QUERY))
        return mapOf("items" to items(body).map { keep(it, RUN) }, "next_cursor" to body["next_cursor"])
    }

    fun reconciliationBreaks(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "payment.inquiry")
        query["run_id"]?.let { checkId(it) }
        val body = ask("/reconciliation/breaks", pick(query, BREAK_QUERY))
        return mapOf("items" to items(body).map { keep(it, BREAK) }, "next_cursor" to body["next_cursor"])
    }

    /**
     * FC-01 to FC-03 (ADR-0040): the bank's face checks, scores and context only. The FF
     * classification and the face fraud queue need `face_fraud_queue.view`; device IDs are masked
     * without `customer.unmasked`. A field the gateway adds (an image, say) never passes (FC-05).
     */
    fun faceChecks(s: Session, query: Map<String, String?>, extra: List<Pair<String, String>> = emptyList()): Map<String, Any?> {
        allowed(s, "face_checks.view")
        val fraud = may(s, "face_fraud_queue.view")
        if (!fraud && (query["fraud_only"] == "true" || !query["fraud_type"].isNullOrBlank())) {
            throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_PERMITTED", "Not permitted")
        }
        val unmasked = may(s, "customer.unmasked")
        val body = ask("/face-checks", pick(query, FACE_CHECK_QUERY) + extra)
        return mapOf(
            "items" to items(body).map { faceCheck(it, fraud, unmasked) },
            "next_cursor" to body["next_cursor"],
            "fraud_queue" to fraud,
        )
    }

    /** FC-02, with the label action (FC-06) in `allowed_actions` when the roles may start it. */
    fun faceCheck(s: Session, id: String): Map<String, Any?> {
        checkId(id)
        allowed(s, "face_checks.view")
        val row = faceCheck(ask("/face-checks/$id", emptyList()), may(s, "face_fraud_queue.view"), may(s, "customer.unmasked"))
        val label = policy.act(customRoles.user(s), "label_face_check").allow
        return row + mapOf("allowed_actions" to if (label) listOf("label_face_check") else emptyList())
    }

    /** FC-04: counts for a period; the FF counts only with `face_fraud_queue.view`. */
    fun faceCheckStats(s: Session, query: Map<String, String?>): Map<String, Any?> {
        allowed(s, "face_checks.view")
        val fraud = may(s, "face_fraud_queue.view")
        val body = ask("/face-check-stats", pick(query, listOf("from", "to")))

        fun counts(v: Any?): Map<String, Any?> = (v as? Map<*, *>).orEmpty().entries
            .filter { (k, n) -> k is String && k.length <= 64 && n is Number }.associate { (k, n) -> k as String to n }

        fun groups(v: Any?): List<Map<String, Any?>> = (v as? List<*>).orEmpty().filterIsInstance<Map<String, Any?>>()
            .map { keep(it, if (fraud) GROUP else GROUP - "fraud") }
        return keep(body, setOf("from", "to", "total")) + mapOf(
            "by_result" to counts(body["by_result"]),
            "by_failed_step" to counts(body["by_failed_step"]),
            "by_fraud_type" to if (fraud) counts(body["by_fraud_type"]) else null,
            "by_device_model" to groups(body["by_device_model"]),
            "by_sdk_version" to groups(body["by_sdk_version"]),
        ).filterValues { it != null }
    }

    private fun faceCheck(row: Map<String, Any?>, fraud: Boolean, unmasked: Boolean): Map<String, Any?> {
        fun numbers(v: Any?, names: Set<String>): Map<String, Any?>? =
            (v as? Map<*, *>)?.entries?.filter { (k, n) -> k in names && n is Number }?.associate { (k, n) -> k as String to n }
        val kept = keep(row, if (fraud) FACE_CHECK else FACE_CHECK - "fraud_type")
        val device = (row["device"] as? Map<*, *>)?.let { d ->
            mapOf("model" to d["model"] as? String, "os_version" to d["os_version"] as? String, "rooted" to d["rooted"] as? Boolean)
                .filterValues { it != null }
        }
        return (
            kept + mapOf(
                "scores" to numbers(row["scores"], SCORES),
                "durations_ms" to numbers(row["durations_ms"], STEPS),
                "device" to device,
                "device_id" to (row["device_id"] as? String)?.let { if (unmasked) it else mask(it) },
            )
            ).filterValues { it != null }
    }

    // ---- helpers -------------------------------------------------------------------------------

    /** For what a page shows beside its main permission; an unanswered policy shows less. */
    internal fun may(s: Session, permission: String): Boolean = policy.view(customRoles.user(s), permission).allow

    internal fun allowed(s: Session, permission: String): Decision {
        val d = policy.view(customRoles.user(s), permission)
        if (!d.allow) {
            val status = if (d.reason == "POLICY_UNAVAILABLE") HttpStatus.SERVICE_UNAVAILABLE else HttpStatus.FORBIDDEN
            throw ApiProblem(status, d.reason ?: "NOT_PERMITTED", "Not permitted")
        }
        return d
    }

    internal fun ask(path: String, query: List<Pair<String, String>>): Map<String, Any?> {
        val r = gateway.read(path, query)
        return when {
            r.status != null && r.status in 200..299 -> r.body.orEmpty()
            r.status == 404 -> throw ApiProblem(HttpStatus.NOT_FOUND, r.code ?: "NOT_FOUND", "not found")
            r.status == 400 -> throw ApiProblem(HttpStatus.BAD_REQUEST, r.code ?: "INVALID_REQUEST", "the gateway refused the query")
            r.status == 409 && r.code == "NOT_TESTABLE" -> throw ApiProblem(HttpStatus.CONFLICT, r.code, "there is no connection to test")
            r.status == 403 -> throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_PERMITTED", "Not permitted")
            r.status in setOf(501, 503) && r.code in EXPLAINED ->
                throw ApiProblem(HttpStatus.valueOf(r.status!!), r.code!!, "not available for this payment now")
            else -> throw ApiProblem(HttpStatus.BAD_GATEWAY, "GATEWAY_UNAVAILABLE", "the gateway did not answer; try again")
        }
    }

    private fun shape(row: Map<String, Any?>, fields: Set<String>, d: Decision): Map<String, Any?> {
        val kept = keep(row, if (d.fraudScores) fields else fields - FRAUD)
        if (!d.masked) return kept
        return kept.mapValues { (k, v) -> if (k in MASKED && v is String) mask(v) else v }
    }

    companion object {
        private val ID = Regex("^[a-z]{2,4}_[0-9A-Za-z]{1,40}$")
        private val FPID = Regex("^fp_[0-9A-Za-z]{1,40}$")

        /** Refusals a page explains in its own words (ADR-0075, ADR-0076). */
        private val EXPLAINED =
            setOf("MESSAGES_NOT_OFFERED", "BANK_UNAVAILABLE", "EVIDENCE_CHECK_UNAVAILABLE", "EVIDENCE_NOT_READABLE")
        private val STATS_QUERY = listOf("period", "from", "to", "time_zone")
        private val PAGE_QUERY = listOf("limit", "cursor")
        private val SERVICE = Regex("^[a-z_]{1,30}$")
        private val SDK =
            setOf("min_version", "rollout_percent", "cohorts", "kill_switch", "fallback", "face_check", "version", "changed_at")
        private val SDK_VERSION =
            setOf("version", "rollout_percent", "cohorts", "kill_switch", "changed_at", "changed_by", "approved_by")
        private val SDK_DEVICES = setOf("as_of", "days", "devices", "not_reported")
        private val SDK_FACE_CHECK = setOf("min_match", "min_liveness", "min_rppg", "max_deepfake")
        private val SETTING_FIELD = setOf("name", "type", "required", "applied", "default", "min", "max")
        private val SETTINGS_VERSION = setOf("version", "changed_at", "changed_by", "approved_by")
        private val CONNECTION = setOf("service", "checked", "ok", "latency_ms", "checked_at", "certificate_expires_at")
        private val INTEGRATION =
            setOf(
                "service",
                "state",
                "state_reason",
                "since",
                "checked_at",
                "last_success_at",
                "latency_ms_p95",
                "error_rate",
                "answers",
                "unknown_count",
                "certificate_expires_at",
            )
        private val SEARCH_QUERY = listOf("q", "status", "merchant_id", "amount_min", "amount_max", "from", "to") + PAGE_QUERY
        private val SUMMARY =
            setOf(
                "id", "end_to_end_id", "status", "amount", "currency", "merchant_id", "channel", "customer_fpid", "masked_account",
                "created_at",
            )
        private val DETAIL =
            SUMMARY +
                setOf(
                    "fee", "funding_source_type", "iburaq_reference", "terminal_id", "reason_code", "station", "risk_band", "updated_at",
                    "recall_until", "retry_until",
                )
        private val RECALL = setOf("id", "payment_id", "status", "reason_code", "answer_code", "requested_at", "answered_at")
        private val REFUND = setOf("id", "payment_id", "status", "amount", "currency")
        private val JOURNEY = setOf("id", "type", "occurred_at", "station", "duration_ms", "status")
        private val EXCEPTION_QUERY = listOf("status", "type", "payment_id") + PAGE_QUERY
        private val EXCEPTION =
            setOf(
                "id", "type", "payment_id", "owner", "status", "due_at", "raised_at", "updated_at", "fixes_applied", "reason", "amount",
                "currency", "payment_status", "payment_reason_code",
            )
        private val DISPUTE = setOf("kind", "channel", "scheme_reference", "outcome", "closed_at")
        private val DISPUTABLE = setOf("CREDITED", "FINAL", "REFUNDED")
        private val CHANGE = setOf("at", "before_status", "after_status", "owner", "fix", "reason", "actor", "checker")
        private val RUN = setOf("id", "business_date", "rail", "status", "matched", "breaks")
        private val BREAK_QUERY = listOf("run_id") + PAGE_QUERY
        private val BREAK = setOf("id", "run_id", "payment_id", "end_to_end_id", "kind", "exception_id")
        private val FACE_CHECK_QUERY =
            listOf(
                "result", "fraud_type", "fraud_only", "device_model", "sdk_version", "from", "to", "match_min", "match_max",
                "liveness_min", "liveness_max", "deepfake_min", "deepfake_max",
            ) + PAGE_QUERY

        /** gateway-v1 FaceCheck: scores and context; there is no field for a face (FC-05). */
        private val FACE_CHECK =
            setOf(
                "id", "created_at", "payment_id", "result", "reason_code", "failed_step", "fraud_type", "rppg_pulse", "camera_integrity",
                "attestation", "model_version", "sdk_version", "label", "labelled_at",
            )
        private val SCORES = setOf("match", "liveness", "rppg", "deepfake")
        private val STEPS = setOf("capture", "geometry", "rppg", "deepfake", "match", "signing")
        private val GROUP = setOf("key", "total", "failed", "fraud")

        /** BRD "Exception types and allowed fixes" as dashboard actions (ADR-0028). */
        val FIXES: Map<String, List<String>> =
            mapOf(
                "EX-01" to listOf("send_inquiry"),
                "EX-02" to listOf("retry_technical_reject"),
                "EX-04" to listOf("send_inquiry"),
                "EX-05" to listOf("resend_merchant_webhook"),
                "EX-06" to listOf("request_recall", "request_refund"),
                "EX-07" to listOf("match_reconciliation"),
                "EX-08" to listOf("request_recall", "request_refund"),
                "EX-09" to listOf("adjust_fee"),
                // EX-10 is raised once the bank has confirmed the cancellation and the till has been
                // told DECLINED: its retries are the engine's own, with the same key; after that the
                // customer pays again (ADR-0049). Assign, resolve or write off only.
                "EX-10" to emptyList(),
            )

        /** Any exception may be assigned, resolved with a reason, or written off. */
        val EVERY_TYPE = listOf("update_exception", "write_off_exception")
        private val FRAUD = setOf("risk_band")

        /** Customer identifiers: masked unless the role may see customer data (BRD rule 4). */
        private val MASKED = setOf("customer_fpid")

        fun mask(v: String): String {
            if (v.length <= 6) return "…"
            val prefix = v.substringBefore('_', "")
            return (if (prefix.isEmpty()) "" else "${prefix}_") + "…" + v.takeLast(3)
        }

        fun checkId(id: String) {
            if (!ID.matches(id)) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_ID", "not an ID")
        }

        fun pick(query: Map<String, String?>, allowed: List<String>): List<Pair<String, String>> =
            allowed.mapNotNull { k -> query[k]?.takeIf { it.isNotBlank() && it.length <= 200 }?.let { k to it } }

        fun keep(row: Map<String, Any?>, fields: Set<String>): Map<String, Any?> = row.filterKeys { it in fields }

        @Suppress("UNCHECKED_CAST")
        fun items(body: Map<String, Any?>): List<Map<String, Any?>> =
            (body["items"] as? List<Any?>).orEmpty().filterIsInstance<Map<String, Any?>>()
    }
}
