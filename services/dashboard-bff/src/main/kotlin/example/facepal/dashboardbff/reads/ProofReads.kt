package example.facepal.dashboardbff.reads

import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.reads.Reads.Companion.checkId
import example.facepal.dashboardbff.reads.Reads.Companion.mask
import org.springframework.stereotype.Component

/**
 * What proves a payment: the ISO 20022 messages the bank exchanged (TX-05, ADR-0075) and the
 * approval the customer's phone signed (TX-06, ADR-0076). Each is fetched when someone opens it,
 * and each opening is in the audit log.
 */
@Component
class ProofReads(private val reads: Reads, private val audit: AuditLog) {
    /**
     * The BRD gives the message trail to the roles that see the journey, and some of those see no
     * customer data. They get each message's type, time and status and its technical fields; every
     * other value is hidden, and the raw XML, which names accounts and people, is left out.
     */
    fun messages(s: Session, id: String): Map<String, Any?> {
        checkId(id)
        reads.allowed(s, "journey.view")
        val unmasked = reads.may(s, "customer.unmasked")
        val body = reads.ask("/payments/$id/messages", listOf("limit" to "500"))
        audit.append(s.tenant, s.userId, s.roles, "payment.messages", id, "OK", unmasked = unmasked)
        val rows =
            (body["items"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { m ->
                MESSAGE.associateWith { m[it] as? String }.filterValues { it != null } +
                    mapOf(
                        "formatted" to m["formatted"]?.let { if (unmasked) it else hide(it) },
                        "raw_xml" to (m["raw_xml"] as? String)?.takeIf { unmasked },
                    ).filterValues { it != null }
            }
        return mapOf("items" to rows, "masked" to !unmasked)
    }

    fun evidence(s: Session, id: String): Map<String, Any?> {
        checkId(id)
        val d = reads.allowed(s, "transactions.view")
        val body = reads.ask("/payments/$id/evidence", emptyList())
        audit.append(s.tenant, s.userId, s.roles, "payment.evidence", id, "OK", unmasked = !d.masked)
        val shown = body.filterKeys { it in EVIDENCE }.mapValues { (k, v) -> if (d.masked && k in DEVICE && v is String) mask(v) else v }
        val signed = (body["challenge"] as? Map<*, *>)?.entries?.filter { it.key in SIGNED }?.associate { it.key.toString() to it.value }
        return (if (signed == null) shown else shown + ("challenge" to signed)) + ("masked" to d.masked)
    }

    companion object {
        private val MESSAGE = listOf("type", "direction", "timestamp", "status_code")
        private val DEVICE = setOf("key_id", "device_id")
        private val EVIDENCE =
            DEVICE + setOf("signature_valid", "differs", "attestation", "liveness_evidence_sha256", "checked_at")

        /** The nonce and the account reference are not here, whatever the gateway sends. */
        private val SIGNED =
            setOf("request_id", "amount", "currency", "merchant_id", "merchant_name", "terminal_id", "step_up", "issued_at", "signed_at")

        /**
         * Fields that say nothing about a person or an account, by ISO 20022 element name. An allow
         * list, because a bank's own system may add elements FacePal has never seen.
         */
        private val TECHNICAL =
            setOf(
                "MsgId", "CreDtTm", "NbOfTxs", "SttlmMtd", "InstrId", "EndToEndId", "TxId", "UETR", "IntrBkSttlmAmt", "IntrBkSttlmDt",
                "ChrgBr", "BICFI", "OrgnlMsgId", "OrgnlMsgNmId", "OrgnlEndToEndId", "OrgnlTxId", "OrgnlIntrBkSttlmAmt", "StsId", "TxSts",
                "GrpSts", "StsReqId", "AccptncDtTm", "CxlId", "CxlStsId", "TxCxlSts", "Cd",
            )

        internal fun hide(node: Any?, name: String = ""): Any? = when (node) {
            is Map<*, *> -> node.entries.associate { (k, v) -> k.toString() to if (name in TECHNICAL) v else hide(v, k.toString()) }
            is List<*> -> node.map { hide(it, name) }
            else -> if (name in TECHNICAL) node else "…"
        }
    }
}
