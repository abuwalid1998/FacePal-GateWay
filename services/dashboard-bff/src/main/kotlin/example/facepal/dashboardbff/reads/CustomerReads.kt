package example.facepal.dashboardbff.reads

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.reads.Reads.Companion.checkId
import example.facepal.dashboardbff.reads.Reads.Companion.items
import example.facepal.dashboardbff.reads.Reads.Companion.keep
import example.facepal.dashboardbff.reads.Reads.Companion.mask
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Component

/**
 * The Customers module's reads (CU-01, CU-02, CU-05, ADR-0043): the FPID vault's profile through
 * gateway-v1, each device with its last 10 face checks, and the customer's payments and face
 * checks found by their device IDs. The module needs `transactions.view`; without
 * `customer.unmasked` the FPID, device and payment method IDs are masked, the blocks' reasons
 * withheld and no action offered. A masked reader reaches a customer by one of their payments
 * (the ref is then a payment ID) and never learns the FPID. An unmasked profile is audited.
 * Payment methods are ID, type, label and the masked reference: never a card number (CU-01).
 */
@Component
class CustomerReads(
    private val reads: Reads,
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val audit: AuditLog,
) {
    /** CU-01, CU-02. [ref] is an FPID or, for a masked reader, one of the customer's payments. */
    fun profile(s: Session, ref: String): Map<String, Any?> {
        val (fpid, row) = customer(s, ref)
        val unmasked = reads.may(s, UNMASKED)
        val checks = reads.may(s, "face_checks.view")
        val devices = devices(row).map { d ->
            val id = d["id"] as? String
            val kept = keep(d, DEVICE) + mapOf(
                "id" to id?.let { if (unmasked) it else mask(it) },
                "attestations" to list(d["attestations"]).map { keep(it, ATTESTATION) },
            )
            if (!checks || id == null) return@map kept
            val last = items(reads.faceChecks(s, emptyMap(), listOf("device_id" to id, "limit" to "10")))
            // The newest check is exact; the vault's own last use is to the hour (ADR-0079).
            kept + mapOf("face_checks" to last, "last_used_at" to (last.firstOrNull()?.get("created_at") ?: kept["last_used_at"]))
        }
        if (unmasked) audit.append(s.tenant, s.userId, s.roles, "customer.view", fpid, "OK", unmasked = true)
        val blocks = list(row["blocks"]).map { b ->
            val kept = keep(b, if (unmasked) BLOCK else BLOCK - "reason")
            if (unmasked) kept else kept.mapValues { (k, v) -> if (k == "device_id" && v is String) mask(v) else v }
        }
        val methods = list(row["payment_methods"]).map { m ->
            val kept = keep(m, METHOD)
            if (unmasked) kept else kept.mapValues { (k, v) -> if (k == "id" && v is String) mask(v) else v }
        }
        return keep(row, PROFILE) + mapOf(
            "fpid" to if (unmasked) fpid else mask(fpid),
            "limits" to (row["limits"] as? Map<*, *>)?.let { keep(strings(it), LIMITS) },
            "limit_caps" to (row["limit_caps"] as? Map<*, *>)?.let { keep(strings(it), CAPS) },
            "masked_accounts" to (row["masked_accounts"] as? List<*>).orEmpty().filterIsInstance<String>(),
            "payment_methods" to methods,
            "blocks" to blocks,
            "devices" to devices,
            "masked" to !unmasked,
            "allowed_actions" to if (unmasked) actions(s, row) else emptyList(),
        ).filterValues { it != null }
    }

    /** CU-05: the same search as the transaction list, for the customer's devices. */
    fun payments(s: Session, ref: String, query: Map<String, String?>): Map<String, Any?> {
        val ids = deviceIds(customer(s, ref).second)
        if (ids.isEmpty()) return mapOf("items" to emptyList<Any>(), "next_cursor" to null)
        return reads.search(s, query - "device_id", ids.map { "device_id" to it })
    }

    /** CU-05: the customer's face checks across their devices, newest first. */
    fun faceChecks(s: Session, ref: String, query: Map<String, String?>): Map<String, Any?> {
        val ids = deviceIds(customer(s, ref).second)
        if (ids.isEmpty()) return mapOf("items" to emptyList<Any>(), "next_cursor" to null)
        return reads.faceChecks(s, query - "device_id", ids.map { "device_id" to it })
    }

    private fun customer(s: Session, ref: String): Pair<String, Map<String, Any?>> {
        checkId(ref)
        reads.allowed(s, VIEW)
        val fpid = if (ref.startsWith("fp_")) {
            ref
        } else {
            reads.ask("/payments/$ref", emptyList())["customer_fpid"] as? String
                ?: throw ApiProblem(HttpStatus.NOT_FOUND, "CUSTOMER_NOT_FOUND", "not found")
        }
        checkId(fpid)
        return fpid to reads.ask("/customers/$fpid", emptyList())
    }

    /** What the roles may start on this customer now: nothing once FacePal is switched off. */
    private fun actions(s: Session, row: Map<String, Any?>): List<String> {
        if (row["status"] == "SWITCHED_OFF") return emptyList()
        val lifted = list(row["blocks"]).none { it["active"] == true }
        val candidates = CUSTOMER_ACTIONS.filter { it != "unblock_customer" || !lifted }
        val user = customRoles.user(s)
        return candidates.filter { policy.act(user, it).allow }
    }

    private fun strings(m: Map<*, *>): Map<String, Any?> = m.entries.filter { it.value is String }.associate { (k, v) -> k.toString() to v }

    companion object {
        private fun devices(row: Map<String, Any?>) = list(row["devices"]).take(MAX_DEVICES)

        internal fun deviceIds(row: Map<String, Any?>) = devices(row).mapNotNull { it["id"] as? String }.filter { ID.matches(it) }

        private fun list(v: Any?): List<Map<String, Any?>> =
            (v as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { m -> m.entries.associate { (k, x) -> k.toString() to x } }

        private const val VIEW = "transactions.view"
        private const val UNMASKED = "customer.unmasked"

        /** gateway-v1 `device_id` takes at most 20. */
        private const val MAX_DEVICES = 20
        private val ID = Regex("^[a-z]{2,4}_[0-9A-Za-z]{1,40}$")
        private val PROFILE = setOf("status", "enrolled_at", "consent_at", "idplus_link", "reenrolment_requested_at")
        private val LIMITS = setOf("per_payment", "per_day", "currency")
        private val CAPS = LIMITS + setOf("iburaq_per_payment", "iburaq_per_day")
        private val METHOD = setOf("id", "type", "label", "masked_reference", "is_default")
        private val BLOCK = setOf(
            "id", "scope", "device_id", "reason_code", "reason", "created_at", "created_by", "expires_at", "lifted_at", "lifted_by",
            "active",
        )
        private val DEVICE = setOf("model", "os", "platform", "sdk_version", "status", "enrolled_at", "revoked_at", "last_used_at")
        private val ATTESTATION = setOf("at", "type", "sha256")
        private val CUSTOMER_ACTIONS = listOf("block_customer", "unblock_customer", "change_customer_limits", "force_re_enrolment")
    }
}
