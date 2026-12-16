package example.facepal.dashboardbff.reads

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reads.Reads.Companion.checkId
import example.facepal.dashboardbff.reads.Reads.Companion.items
import example.facepal.dashboardbff.reads.Reads.Companion.keep
import example.facepal.dashboardbff.reads.Reads.Companion.mask
import example.facepal.dashboardbff.reads.Reads.Companion.pick
import org.springframework.stereotype.Component

/**
 * The Fraud centre's reads (FD-01 to FD-10, ADR-0041), from the risk engine and, for held
 * payments, the transaction engine, through gateway-v1. Every page needs `fraud_scores.view`
 * (FRA, FRM, CMP, AUD). FPIDs and device IDs are masked without `customer.unmasked`; an
 * unmasked case is audited, and notes, which may name the customer, go only to those who see
 * customer data. Each answer says which actions the roles may start
 * (`allowed_actions`, asked of the policy), so the browser never decides.
 */
@Component
class FraudReads(private val reads: Reads, private val policy: Policy, private val customRoles: CustomRoles, private val audit: AuditLog) {
    /** FD-02: the payment's score, band, model and reasons. */
    fun risk(s: Session, paymentId: String): Map<String, Any?> {
        checkId(paymentId)
        reads.allowed(s, VIEW)
        val body = reads.ask("/payments/$paymentId/risk", emptyList())
        val details = list(body["reason_details"]).map { keep(it, setOf("code", "text", "points")) }
        return keep(body, RISK) + mapOf("reason_details" to details)
    }

    /** FD-01: the queue, P1 first; filters from an allow-list. */
    fun alerts(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val unmasked = reads.may(s, UNMASKED)
        val body = reads.ask("/fraud/alerts", pick(query, ALERT_QUERY))
        return mapOf(
            "items" to items(body).map { alert(it, unmasked) },
            "next_cursor" to body["next_cursor"],
            "allowed_actions" to actions(s, ALERT_ACTIONS),
        )
    }

    /** FD-03: held payments, ending soonest first. */
    fun holds(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val body = reads.ask("/fraud/holds", pick(query, PAGE_QUERY))
        return mapOf(
            "items" to items(body).map { keep(it, HOLD) },
            "next_cursor" to body["next_cursor"],
            "allowed_actions" to actions(s, listOf("decide_hold")),
        )
    }

    fun cases(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val unmasked = reads.may(s, UNMASKED)
        val body = reads.ask("/fraud/cases", pick(query, listOf("status") + PAGE_QUERY))
        return mapOf(
            "items" to items(body).map { case(it, unmasked, entries = false) },
            "next_cursor" to body["next_cursor"],
            "allowed_actions" to actions(s, listOf("create_fraud_case")),
        )
    }

    /** FD-04 to FD-06: one case with its timeline and what may be done to it now. */
    fun case(s: Session, id: String): Map<String, Any?> {
        checkId(id)
        reads.allowed(s, VIEW)
        val unmasked = reads.may(s, UNMASKED)
        val row = case(reads.ask("/fraud/cases/$id", emptyList()), unmasked, entries = true)
        if (unmasked) audit.append(s.tenant, s.userId, s.roles, "fraud_case.view", id, "OK", unmasked = true)
        val closed = row["status"] in setOf("CONFIRMED_FRAUD", "CLOSED")
        return row + ("allowed_actions" to actions(s, if (closed) CLOSED_CASE_ACTIONS else OPEN_CASE_ACTIONS))
    }

    /** FD-07: the watchlists; the values are customer and device identifiers, so masked as such. */
    fun watchlists(s: Session): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val unmasked = reads.may(s, UNMASKED)
        val body = reads.ask("/fraud/watchlists", emptyList())
        val entries = list(body["entries"]).map { e ->
            val kept = keep(e, WATCHLIST_ENTRY)
            if (unmasked || kept["kind"] == "merchant") kept else kept + ("value" to (kept["value"] as? String)?.let(::mask))
        }
        return mapOf(
            "entries" to entries,
            "masked" to !unmasked,
            "allowed_actions" to if (unmasked) actions(s, listOf("update_watchlists")) else emptyList(),
        )
    }

    /** FD-08: every setting with FacePal's limit. */
    fun rules(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val body = reads.ask("/fraud/rules", pick(query, PAGE_QUERY))
        return mapOf(
            "items" to items(body).map { keep(it, RULE) },
            "next_cursor" to body["next_cursor"],
            "allowed_actions" to actions(s, listOf("propose_rule_change")),
        )
    }

    /** FD-09. */
    fun stats(s: Session, query: Map<String, String?>): Map<String, Any?> {
        reads.allowed(s, VIEW)
        val body = reads.ask("/fraud/stats", pick(query, listOf("from", "to")))
        val saved = list(body["value_saved"]).map { keep(it, setOf("currency", "amount")) }
        return keep(body, STATS) +
            mapOf("by_type" to counts(body["by_type"]), "by_priority" to counts(body["by_priority"]), "value_saved" to saved)
    }

    private fun alert(row: Map<String, Any?>, unmasked: Boolean): Map<String, Any?> {
        val kept = keep(row, ALERT)
        // A note may name the customer: only for those who see customer data.
        return if (unmasked) kept else (kept - "note").mapValues { (k, v) -> if (k == "device_id" && v is String) mask(v) else v }
    }

    private fun case(row: Map<String, Any?>, unmasked: Boolean, entries: Boolean): Map<String, Any?> {
        val out = keep(row, CASE).toMutableMap()
        (row["parties"] as? Map<*, *>)?.let { out["parties"] = parties(it, unmasked) }
        if (entries) {
            out["entries"] = list(row["entries"]).map { e ->
                val kept = keep(e, if (unmasked) ENTRY else ENTRY - "text").toMutableMap()
                (e["evidence"] as? Map<*, *>)?.let { ev -> kept["evidence"] = ev.filterKeys { it in setOf("name", "reference", "sha256") } }
                (e["parties"] as? Map<*, *>)?.let { kept["parties"] = parties(it, unmasked) }
                kept
            }
        }
        return out
    }

    private fun parties(p: Map<*, *>, unmasked: Boolean): Map<String, List<String>> = mapOf(
        "fpids" to strings(p["fpids"]).map { if (unmasked) it else mask(it) },
        "device_ids" to strings(p["device_ids"]).map { if (unmasked) it else mask(it) },
        "merchant_ids" to strings(p["merchant_ids"]),
    )

    private fun actions(s: Session, candidates: List<String>): List<String> {
        val user = customRoles.user(s)
        return candidates.filter { policy.act(user, it).allow }
    }

    private fun counts(v: Any?): Map<String, Any?> = (v as? Map<*, *>).orEmpty().entries
        .filter { (k, n) -> k is String && k.length <= 64 && n is Number }.associate { (k, n) -> k as String to n }

    private fun list(v: Any?): List<Map<String, Any?>> =
        (v as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { m -> m.entries.associate { (k, x) -> k.toString() to x } }

    private fun strings(v: Any?): List<String> = (v as? List<*>).orEmpty().filterIsInstance<String>()

    companion object {
        private const val VIEW = "fraud_scores.view"
        private const val UNMASKED = "customer.unmasked"
        private val PAGE_QUERY = listOf("limit", "cursor")
        private val ALERT_QUERY = listOf("status", "priority", "type", "assignee", "merchant_id", "from", "to") + PAGE_QUERY
        private val RISK = setOf("score", "band", "model_version", "reasons", "action", "rules_version", "assessed_at")

        /** gateway-v1 FraudAlert, without the FPID; the note stays in the risk engine's own view. */
        private val ALERT = setOf(
            "id", "type", "priority", "status", "assignee", "payment_id", "created_at", "score", "band", "fraud_type", "amount",
            "currency", "merchant_id", "device_id", "watchlist_kind", "ack_due_at", "resolve_due_at", "acknowledged_at",
            "escalated_at", "escalated_to", "closed_at", "case_id", "note",
        )
        private val HOLD = setOf("payment_id", "amount", "currency", "merchant_id", "risk_band", "held_at", "hold_until")
        private val CASE = setOf(
            "id", "status", "title", "payment_ids", "closure_reason", "approver", "created_at", "updated_at", "created_by", "closed_at",
            "referred_at", "alert_ids", "open_tasks",
        )
        private val ENTRY = setOf("id", "kind", "at", "actor", "text", "task_id", "done", "status", "payment_ids")
        private val WATCHLIST_ENTRY = setOf("kind", "value", "expires_at", "reason", "added_at", "added_by")
        private val RULE = setOf("id", "description", "enabled", "value", "unit", "currency", "level", "stricter", "facepal_limit")
        private val STATS = setOf("from", "to", "total", "open", "closed_fraud", "closed_genuine", "median_minutes_to_close", "breached")
        private val ALERT_ACTIONS = listOf("update_fraud_alert", "create_fraud_case")

        /** FD-05: what an open case offers; actions whose service is not built yet answer 501 (ADR-0033). */
        private val OPEN_CASE_ACTIONS = listOf(
            "update_fraud_case",
            "add_case_entry",
            "refer_case_to_compliance",
            "close_case_as_fraud",
            "block_customer",
            "request_recall",
            "suspend_merchant",
        )
        private val CLOSED_CASE_ACTIONS = listOf("reopen_case", "refer_case_to_compliance")
    }
}
