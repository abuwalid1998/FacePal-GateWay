package example.facepal.riskengine.api

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.common.AccountFingerprint
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

data class WatchlistEntry(val kind: String, val value: String, val expiresAt: Instant? = null, val reason: String? = null)

/**
 * The bank's watchlists (FD-07, ADR-0041): devices, FPIDs, merchants and accounts (by fingerprint,
 * ADR-0079). Replaced as a whole by
 * `putWatchlists`; an entry kept from before keeps who added it and when. Matched at every
 * assessment ([match]); an expired entry is ignored and dropped at the next change. What a change
 * drops is kept in `fraud_watchlist_removed` for RP-18 (ADR-0069).
 */
class Watchlists(
    private val jdbc: JdbcClient,
    private val idempotency: IdempotentResponses,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    fun get(tenant: String): Map<String, Any?> {
        val entries = jdbc.sql(
            """
            SELECT kind, value, expires_at, reason, added_at, added_by FROM fraud_watchlist
            WHERE tenant_id = :t AND (expires_at IS NULL OR expires_at > :now) ORDER BY kind, value
            """.trimIndent(),
        ).param("t", tenant).param("now", Timestamp.from(clock.instant())).query { rs, _ ->
            linkedMapOf(
                "kind" to rs.getString("kind"),
                "value" to rs.getString("value"),
                "expires_at" to rs.getTimestamp("expires_at")?.toInstant()?.toString(),
                "reason" to rs.getString("reason"),
                "added_at" to rs.getTimestamp("added_at").toInstant().toString(),
                "added_by" to rs.getString("added_by"),
            ).filterValues { it != null }
        }.list()
        fun of(kind: String) = entries.filter { it["kind"] == kind }.map { it["value"] }
        return linkedMapOf("entries" to entries, "devices" to of("device"), "fpids" to of("fpid"), "merchants" to of("merchant"))
    }

    fun put(tenant: String, entries: List<WatchlistEntry>, actor: String, key: String, fingerprint: String): StoredResponse =
        idempotency.execute("fraud-watchlists", key, tenant, fingerprint) {
            val now = clock.instant().truncatedTo(ChronoUnit.MILLIS)
            if (entries.size > MAX) throw invalid("entries")
            for (e in entries) {
                if (e.kind !in KINDS || !Cases.PARTY.matches(e.value) || (e.reason?.length ?: 0) > 200) throw invalid("entries")
                if (e.kind == "account" && !AccountFingerprint.isOne(e.value)) throw invalid("entries")
                if (e.expiresAt != null && !e.expiresAt.isAfter(now)) throw invalid("entries.expires_at")
            }
            if (entries.map { it.kind to it.value }.toSet().size != entries.size) throw invalid("entries")
            val before = jdbc.sql("SELECT kind, value, added_at, added_by FROM fraud_watchlist WHERE tenant_id = :t FOR UPDATE")
                .param("t", tenant).query { rs, _ -> (rs.getString(1) to rs.getString(2)) to (rs.getTimestamp(3) to rs.getString(4)) }
                .list().toMap()
            val kept = entries.map { it.kind to it.value }.toSet()
            for ((kind, value) in before.keys - kept) {
                jdbc.sql(
                    """
                    INSERT INTO fraud_watchlist_removed
                      (tenant_id, kind, value, expires_at, reason, added_at, added_by, removed_at, removed_by)
                    SELECT tenant_id, kind, value, expires_at, reason, added_at, added_by, :now, :by FROM fraud_watchlist
                    WHERE tenant_id = :t AND kind = :k AND value = :v
                    """.trimIndent(),
                ).param("t", tenant).param("k", kind).param("v", value).param("now", Timestamp.from(now)).param("by", actor).update()
            }
            jdbc.sql("DELETE FROM fraud_watchlist WHERE tenant_id = :t").param("t", tenant).update()
            for (e in entries) {
                val (at, by) = before[e.kind to e.value] ?: (Timestamp.from(now) to actor)
                jdbc.sql(
                    """
                    INSERT INTO fraud_watchlist (tenant_id, kind, value, expires_at, reason, added_at, added_by)
                    VALUES (:t, :k, :v, :exp, :reason, :at, :by)
                    """.trimIndent(),
                ).param("t", tenant).param("k", e.kind).param("v", e.value)
                    .param("exp", e.expiresAt?.let(Timestamp::from), java.sql.Types.TIMESTAMP)
                    .param("reason", e.reason).param("at", at).param("by", by).update()
            }
            StoredResponse(200, mapper.writeValueAsString(get(tenant)))
        }

    /** The first watched kind among the payment's FPID, device, account and merchant, or null. */
    fun match(tenant: String, fpid: String, deviceId: String, merchantId: String, account: String?, now: Instant): String? = jdbc.sql(
        """
        SELECT kind FROM fraud_watchlist
        WHERE tenant_id = :t AND (expires_at IS NULL OR expires_at > :now)
          AND ((kind = 'fpid' AND value = :f) OR (kind = 'device' AND value = :d) OR (kind = 'merchant' AND value = :m)
            OR (kind = 'account' AND value = :a))
        """.trimIndent(),
    ).param("t", tenant).param("now", Timestamp.from(now)).param("f", fpid).param("d", deviceId).param("m", merchantId)
        .param("a", account)
        .query(String::class.java).list().minByOrNull { KINDS.indexOf(it) }

    private fun invalid(field: String) = ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "$field does not follow the contract")

    companion object {
        const val MAX = 5000
        val KINDS = listOf("fpid", "device", "account", "merchant")
    }
}
