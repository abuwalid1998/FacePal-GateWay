package example.facepal.dashboardbff.audit

import org.slf4j.MDC
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.security.SecureRandom
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit

data class AuditEntry(
    val position: Long,
    val id: String,
    val at: Instant,
    val userId: String,
    val roles: String,
    val event: String,
    val obj: String,
    val outcome: String,
    val unmasked: Boolean,
    val traceId: String?,
    val prevHash: String,
    val hash: String,
    /** 1 before ADR-0071; from 2 on the hash also covers [clientIp] and [change]. */
    val v: Int = 2,
    val clientIp: String? = null,
    val change: String? = null,
)

data class ChainCheck(val ok: Boolean, val entries: Long, val brokenAt: Long?)

/**
 * The dashboard's audit log (BRD 'Audit'; ADR-0026). Append only: a database trigger refuses
 * UPDATE, DELETE and TRUNCATE, and every entry carries SHA-256(previous hash, its own fields), so
 * an edit made with the trigger switched off breaks [verify] at that entry. Entries name users,
 * roles, actions and object IDs, never customer data; a person's entry has the address they acted
 * from, and a change has its values before and after (ADR-0071). Appending joins the caller's
 * transaction: an action and its audit entry commit together or not at all.
 */
@Component
class AuditLog(private val jdbc: JdbcClient, private val tx: TransactionTemplate, private val clock: Clock) {
    fun append(
        tenant: String,
        userId: String,
        roles: List<String>,
        event: String,
        obj: String,
        outcome: String,
        unmasked: Boolean = false,
        change: Change? = null,
    ): AuditEntry = tx.execute {
        jdbc.sql("INSERT INTO audit_head (tenant_id, position, hash) VALUES (:t, 0, :h) ON CONFLICT (tenant_id) DO NOTHING")
            .param("t", tenant)
            .param("h", GENESIS)
            .update()
        val (last, prev) =
            jdbc
                .sql("SELECT position, hash FROM audit_head WHERE tenant_id = :t FOR UPDATE")
                .param("t", tenant)
                .query { rs, _ -> rs.getLong(1) to rs.getString(2) }
                .single()
        val draft =
            AuditEntry(
                position = last + 1,
                id = "aud_" + randomHex(12),
                at = clock.instant().truncatedTo(ChronoUnit.MICROS),
                userId = userId.take(80),
                roles = roles.joinToString(",").take(200),
                event = event.take(40),
                obj = obj.take(160),
                outcome = outcome.take(40),
                unmasked = unmasked,
                traceId = MDC.get("trace_id")?.takeIf { TRACE.matches(it) },
                prevHash = prev,
                hash = "",
                clientIp = if (userId == SYSTEM) null else ClientIp.current(),
                change = change?.json(),
            )
        val entry = draft.copy(hash = hashOf(tenant, draft))
        jdbc
            .sql(
                """
                    INSERT INTO audit_log (tenant_id, position, id, at, user_id, roles, event, object, outcome, unmasked, trace_id, prev_hash, hash,
                                           v, client_ip, change_values)
                    VALUES (:t, :pos, :id, :at, :u, :roles, :ev, :obj, :out, :unm, :trace, :prev, :hash, :v, :ip, :change)
                """.trimIndent(),
            ).param("t", tenant)
            .param("pos", entry.position)
            .param("id", entry.id)
            .param("at", Timestamp.from(entry.at))
            .param("u", entry.userId)
            .param("roles", entry.roles)
            .param("ev", entry.event)
            .param("obj", entry.obj)
            .param("out", entry.outcome)
            .param("unm", entry.unmasked)
            .param("trace", entry.traceId)
            .param("prev", entry.prevHash)
            .param("hash", entry.hash)
            .param("v", entry.v)
            .param("ip", entry.clientIp)
            .param("change", entry.change)
            .update()
        jdbc.sql("UPDATE audit_head SET position = :pos, hash = :h WHERE tenant_id = :t")
            .param("pos", entry.position)
            .param("h", entry.hash)
            .param("t", tenant)
            .update()
        entry
    }!!

    fun recent(tenant: String, limit: Int): List<AuditEntry> = jdbc.sql("$SELECT WHERE tenant_id = :t ORDER BY position DESC LIMIT :n")
        .param("t", tenant)
        .param("n", limit.coerceIn(1, 500))
        .query { rs, _ -> row(rs) }
        .list()

    /** AD-05: entries newest first, by event, user and time, before position [before] when paging. */
    fun search(tenant: String, event: String?, user: String?, from: Instant?, to: Instant?, before: Long?, limit: Int): List<AuditEntry> {
        val where =
            listOfNotNull(
                "tenant_id = :t",
                event?.let { "event = :e" },
                user?.let { "user_id = :u" },
                from?.let { "at >= :from" },
                to?.let { "at < :to" },
                before?.let { "position < :before" },
            ).joinToString(" AND ")
        var q = jdbc.sql("$SELECT WHERE $where ORDER BY position DESC LIMIT :n").param("t", tenant).param("n", limit.coerceIn(1, 500))
        event?.let { q = q.param("e", it) }
        user?.let { q = q.param("u", it) }
        from?.let { q = q.param("from", Timestamp.from(it)) }
        to?.let { q = q.param("to", Timestamp.from(it)) }
        before?.let { q = q.param("before", it) }
        return q.query { rs, _ -> row(rs) }.list()
    }

    /** Recomputes the whole chain for [tenant]: every hash, every link and no gaps in positions. */
    fun verify(tenant: String): ChainCheck {
        var prev = GENESIS
        var expected = 1L
        var count = 0L
        var broken: Long? = null
        jdbc.sql("$SELECT WHERE tenant_id = :t ORDER BY position").param("t", tenant).query { rs ->
            if (broken != null) return@query
            val e = row(rs)
            if (e.position != expected || e.prevHash != prev || e.hash != hashOf(tenant, e)) broken = e.position
            prev = e.hash
            expected++
            count++
        }
        if (broken == null) {
            // The head must point at the last entry: a deleted tail would otherwise go unseen.
            val head =
                jdbc.sql("SELECT position, hash FROM audit_head WHERE tenant_id = :t").param("t", tenant)
                    .query { rs, _ -> rs.getLong(1) to rs.getString(2) }.optional().orElse(null)
            if (head != null && (head.first != count || head.second != prev)) broken = count + 1
        }
        return ChainCheck(broken == null, count, broken)
    }

    /** BR-10: the users who were shown unmasked customer data more than [over] times since [since]. */
    fun unmaskedViewers(tenant: String, since: Instant, over: Int): List<String> =
        jdbc.sql("SELECT user_id FROM audit_log WHERE tenant_id = :t AND unmasked AND at >= :since GROUP BY user_id HAVING count(*) > :n")
            .param("t", tenant)
            .param("since", Timestamp.from(since))
            .param("n", over)
            .query(String::class.java)
            .list()

    companion object {
        const val GENESIS = "0000000000000000000000000000000000000000000000000000000000000000"

        /** The user of an entry the dashboard makes itself; it acted from no address. */
        const val SYSTEM = "system"
        const val SELECT =
            "SELECT position, id, at, user_id, roles, event, object, outcome, unmasked, trace_id, prev_hash, hash, " +
                "v, client_ip, change_values FROM audit_log"

        fun row(rs: java.sql.ResultSet) = AuditEntry(
            rs.getLong("position"),
            rs.getString("id"),
            rs.getTimestamp("at").toInstant(),
            rs.getString("user_id"),
            rs.getString("roles"),
            rs.getString("event"),
            rs.getString("object"),
            rs.getString("outcome"),
            rs.getBoolean("unmasked"),
            rs.getString("trace_id"),
            rs.getString("prev_hash"),
            rs.getString("hash"),
            rs.getInt("v"),
            rs.getString("client_ip"),
            rs.getString("change_values"),
        )

        private val TRACE = Regex("^[0-9a-f]{32}$")
        private val random = SecureRandom()

        /** Each field length-prefixed, so no two different entries hash the same input. */
        fun hashOf(tenant: String, e: AuditEntry): String {
            val fields =
                listOf(
                    e.prevHash, tenant, e.position.toString(), e.id, e.at.toString(), e.userId, e.roles, e.event,
                    e.obj, e.outcome, e.unmasked.toString(), e.traceId ?: "",
                ) + if (e.v == 1) emptyList() else listOf("v${e.v}", e.clientIp ?: "", e.change ?: "")
            val md = MessageDigest.getInstance("SHA-256")
            fields.forEach {
                val b = it.toByteArray(Charsets.UTF_8)
                md.update("${b.size}:".toByteArray())
                md.update(b)
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun randomHex(bytes: Int) = ByteArray(bytes).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
    }
}
