package example.facepal.data

import example.facepal.common.IdempotencyConflict
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration

/** The first answer to a write, kept so a repeat gets exactly the same answer. */
data class StoredResponse(val status: Int, val body: String)

/**
 * Idempotency-Key handling for every write API (BRD conventions: a repeat within 24 hours
 * returns the first result; the same key with a different request is a conflict).
 *
 * The key row is inserted and locked in the same database transaction as the work, so the work
 * and the remembered answer commit together, and a concurrent repeat waits for the first call
 * and then returns its answer. If the work throws, nothing is remembered and the caller may retry.
 * Each service's migration creates the `idempotency_keys` table (see the template).
 */
class IdempotentResponses(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val clock: Clock = Clock.systemUTC(),
    private val ttl: Duration = Duration.ofHours(24),
) {
    fun execute(scope: String, key: String, tenantId: String, fingerprint: String, work: () -> StoredResponse): StoredResponse =
        tx.execute {
            require(key.isNotBlank() && key.length <= 255) { "Idempotency-Key is required" }
            val now = clock.instant()
            jdbc
                .sql(
                    """
                    INSERT INTO idempotency_keys (scope, idem_key, tenant_id, fingerprint, created_at)
                    VALUES (:scope, :key, :tenant, :fp, :now) ON CONFLICT (scope, idem_key) DO NOTHING
                    """.trimIndent(),
                ).param("scope", scope)
                .param("key", key)
                .param("tenant", tenantId)
                .param("fp", fingerprint)
                .param("now", Timestamp.from(now))
                .update()
            val row =
                jdbc
                    .sql(
                        """
                        SELECT tenant_id, fingerprint, status, body, created_at FROM idempotency_keys
                        WHERE scope = :scope AND idem_key = :key FOR UPDATE
                        """.trimIndent(),
                    )
                    .param("scope", scope)
                    .param("key", key)
                    .query { rs, _ ->
                        Row(rs.getString(1), rs.getString(2), rs.getObject(3) as Int?, rs.getString(4), rs.getTimestamp(5).toInstant())
                    }.single()
            val expired = row.createdAt.plus(ttl).isBefore(now)
            if (row.status != null && !expired) {
                if (row.fingerprint != fingerprint || row.tenantId != tenantId) {
                    throw IdempotencyConflict("Idempotency-Key reused with a different request")
                }
                return@execute StoredResponse(row.status, row.body ?: "")
            }
            val answer = work()
            jdbc
                .sql(
                    """
                    UPDATE idempotency_keys SET tenant_id = :tenant, fingerprint = :fp, status = :status, body = :body, created_at = :now
                    WHERE scope = :scope AND idem_key = :key
                    """.trimIndent(),
                ).param("tenant", tenantId)
                .param("fp", fingerprint)
                .param("status", answer.status)
                .param("body", answer.body)
                .param("now", Timestamp.from(now))
                .param("scope", scope)
                .param("key", key)
                .update()
            answer
        }!!

    private data class Row(
        val tenantId: String,
        val fingerprint: String,
        val status: Int?,
        val body: String?,
        val createdAt: java.time.Instant,
    )

    companion object {
        /** SHA-256 over the parts that make a request what it is (method, path, body). */
        fun fingerprint(vararg parts: String): String {
            val md = MessageDigest.getInstance("SHA-256")
            parts.forEach {
                md.update(it.toByteArray())
                md.update(0)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
