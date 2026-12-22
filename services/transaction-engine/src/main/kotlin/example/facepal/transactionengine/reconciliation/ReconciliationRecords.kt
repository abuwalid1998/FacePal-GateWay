package example.facepal.transactionengine.reconciliation

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import example.facepal.transactionengine.payments.Payments
import example.facepal.transactionengine.state.State
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.io.OutputStream
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import javax.sql.DataSource

data class BreakOutcome(@JsonProperty("payment_id") val paymentId: String, val kind: String)

/** What a reconciliation run tells the engine (ADR-0034): matched payments and breaks. */
data class Outcomes(
    @JsonProperty("run_id") val runId: String,
    val final: List<String> = emptyList(),
    val breaks: List<BreakOutcome> = emptyList(),
)

/**
 * The engine's side of reconciliation (ADR-0034), for the reconciliation service in the same
 * cell. [export] streams FacePal's records for one bank; [apply] moves matched payments to FINAL
 * and raises EX-07 for breaks, through [Payments] only. IDs, amounts and codes; no account data.
 */
@Component
class ReconciliationRecords(
    dataSource: DataSource,
    private val tx: TransactionTemplate,
    private val payments: Payments,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
) {
    companion object {
        const val HEADER = "kind,payment_id,end_to_end_id,amount,currency,status,settled_at"
        val KINDS = setOf("missing_in_iburaq", "missing_in_facepal", "missing_in_bank", "missing_in_acquirer", "amount_differs")
        const val MAX_ITEMS = 1000
        private val ID = Regex("^[A-Za-z0-9_]{1,64}$")
        private val MAX_WINDOW: Duration = Duration.ofDays(3)

        private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

        /**
         * The bank's account payments (not card payments, which never cross iBURAQ; ADR-0035)
         * sent in [from, to) or still CREDITED with a settlement before `to`;
         * the refunds it sent (it is the merchant's bank) created in the window. Settled means
         * the last CREDITED or REJECTED transition; a refund settles when it completes or fails.
         */
        private val SQL =
            """
            SELECT 'payment' AS kind, p.id AS payment_id, p.end_to_end_id, p.amount, p.currency, p.status,
                   (SELECT max(t.at) FROM payment_transitions t
                     WHERE t.payment_id = p.id AND t.to_status IN ('CREDITED', 'REJECTED')) AS settled_at
              FROM payments p
             WHERE p.tenant_id = ? AND p.rail = 'bank' AND p.sent_at IS NOT NULL AND p.sent_at < ?
               AND (p.sent_at >= ? OR p.status = 'CREDITED')
            UNION ALL
            SELECT 'refund', r.payment_id, r.end_to_end_id, r.amount, r.currency, r.status,
                   CASE WHEN r.status IN ('COMPLETED', 'FAILED') THEN r.updated_at END
              FROM refunds r
             WHERE r.merchant_tenant_id = ? AND r.status IN ('SENT', 'COMPLETED', 'FAILED')
               AND r.created_at >= ? AND r.created_at < ?
             ORDER BY 3
            """.trimIndent()

        /**
         * The bank's card payments (ADR-0078): every one still open, however old, because an
         * acquirer settles days later; and those that changed since `from`, so that a day run
         * again finds what its first run made FINAL. A card refund does not exist yet.
         */
        private val CARDS =
            """
            SELECT 'payment' AS kind, p.id AS payment_id, p.end_to_end_id, p.amount, p.currency, p.status,
                   (SELECT max(t.at) FROM payment_transitions t
                     WHERE t.payment_id = p.id AND t.to_status IN ('CREDITED', 'REJECTED')) AS settled_at
              FROM payments p
             WHERE p.tenant_id = ? AND p.rail = 'card' AND p.sent_at IS NOT NULL AND p.sent_at < ?
               AND (p.status IN ('SUBMITTED', 'SENT', 'UNKNOWN', 'CREDITED') OR p.updated_at >= ?)
             ORDER BY 3
            """.trimIndent()
        val RAILS = setOf("bank", "card")
    }

    private val jdbc = JdbcTemplate(dataSource).apply { fetchSize = 5_000 }

    fun window(from: String?, to: String?): Pair<Instant, Instant> {
        val f = runCatching { Instant.parse(from) }.getOrElse { bad("from") }
        val t = runCatching { Instant.parse(to) }.getOrElse { bad("to") }
        if (!f.isBefore(t) || Duration.between(f, t) > MAX_WINDOW) bad("from must be before to, at most 3 days apart")
        return f to t
    }

    /** Writes the CSV to [out] row by row, from a database cursor, in one read-only transaction. */
    fun export(tenant: String, from: Instant, to: Instant, out: OutputStream, rail: String = "bank") {
        val (start, end) = Timestamp.from(from) to Timestamp.from(to)
        val (sql, args) = if (rail ==
            "card"
        ) {
            CARDS to arrayOf(tenant, end, start)
        } else {
            SQL to arrayOf(tenant, end, start, tenant, start, end)
        }
        val w = out.bufferedWriter()
        w.write(HEADER)
        w.write("\n")
        tx.execute {
            jdbc.query(
                sql,
                { rs ->
                    val settled = rs.getTimestamp("settled_at")?.toInstant()?.toString() ?: ""
                    w.write(
                        listOf(
                            rs.getString("kind"),
                            rs.getString("payment_id"),
                            rs.getString("end_to_end_id"),
                            rs.getString("amount"),
                            rs.getString("currency"),
                            rs.getString("status"),
                            settled,
                        ).joinToString(","),
                    )
                    w.write("\n")
                },
                *args,
            )
        }
        w.flush()
    }

    /** Applies a batch for [tenant]. The answer names what changed, what already had, and what is not the bank's. */
    fun apply(tenant: String, o: Outcomes, key: String, raw: String): StoredResponse {
        if (!ID.matches(o.runId)) bad("run_id")
        if (o.final.size + o.breaks.size > MAX_ITEMS) bad("at most $MAX_ITEMS items in one batch")
        if (o.final.any { !ID.matches(it) } || o.breaks.any { !ID.matches(it.paymentId) }) bad("payment_id")
        if (o.breaks.any { it.kind !in KINDS }) bad("kind")
        return idempotency.execute("recon-outcomes", key, tenant, IdempotentResponses.fingerprint("recon-outcomes", raw)) {
            val finalised = mutableListOf<String>()
            val unchanged = mutableListOf<String>()
            val refused = linkedSetOf<String>()
            for (id in o.final.distinct()) {
                when (payments.reconciled(id, tenant)) {
                    null -> refused += id
                    State.CREDITED -> finalised += id
                    else -> unchanged += id
                }
            }
            val exceptions = linkedMapOf<String, String>()
            for (b in o.breaks.distinctBy { it.paymentId }) {
                val ex = payments.reconciliationBreak(b.paymentId, tenant, b.kind)
                if (ex == null) refused += b.paymentId else exceptions[b.paymentId] = ex
            }
            StoredResponse(
                200,
                mapper.writeValueAsString(
                    mapOf("finalised" to finalised, "unchanged" to unchanged, "refused" to refused.toList(), "exceptions" to exceptions),
                ),
            )
        }
    }
}
