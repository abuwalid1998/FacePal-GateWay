package example.facepal.dashboardbff.notify

import example.facepal.dashboardbff.admin.badRequest
import example.facepal.dashboardbff.admin.refused
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

/** Who a notification is for: one dashboard user, or a role family (or a contact, for escalations). */
sealed interface Recipient {
    data class User(val id: String) : Recipient

    data class Role(val name: String) : Recipient
}

/** What raises a notification; [chain] names the thing it is about, e.g. `action:act_1` or `exception:exc_1`. */
data class NewNotification(
    val code: String,
    val severity: String,
    val to: Recipient,
    val objectId: String,
    val link: String?,
    val chain: String,
    val step: Int = 0,
    val ackDueAt: Instant? = null,
)

/**
 * In-app notifications (NT-01, ADR-0046). Raising one is idempotent: its ID comes from its chain,
 * code, step and recipient. A role's notification reaches everyone holding that role or a clone
 * of it, and one acknowledgement counts for the role. Reading needs `overview.view` (every role).
 */
@Component
class Notifications(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val audit: AuditLog,
    private val clock: Clock,
    private val relay: BankRelay,
) {
    /** Stores [n] unless it was raised before; true when it is new. */
    fun raise(tenant: String, n: NewNotification): Boolean {
        val (user, role) =
            when (val to = n.to) {
                is Recipient.User -> to.id to null
                is Recipient.Role -> null to to.name
            }
        val id = "ntf_" + sha256("$tenant\u0000${n.chain}\u0000${n.code}\u0000${n.step}\u0000${user ?: ""}\u0000${role ?: ""}").take(24)
        val added = jdbc.sql(
            """
            INSERT INTO notifications (tenant_id, id, code, severity, user_id, role, object_id, link, chain, step, ack_due_at, created_at)
            VALUES (:t, :id, :code, :sev, :u, :r, :obj, :link, :chain, :step, :due, :now)
            ON CONFLICT (tenant_id, id) DO NOTHING
            """.trimIndent(),
        ).param("t", tenant)
            .param("id", id)
            .param("code", n.code)
            .param("sev", n.severity)
            .param("u", user)
            .param("r", role)
            .param("obj", n.objectId)
            .param("link", n.link)
            .param("chain", n.chain)
            .param("step", n.step)
            .param("due", n.ackDueAt?.let(Timestamp::from))
            .param("now", Timestamp.from(clock.instant()))
            .update() == 1
        // NT-02: a role's or contact's notification also goes to the bank's channels its routes name.
        if (added && role != null) relay.enqueue(tenant, id, role, n.severity)
        return added
    }

    /** The work started or the thing ended: [chain]'s open notifications (of [code], if given) need nobody any more. */
    fun resolve(tenant: String, chain: String, code: String? = null): Int = jdbc.sql(
        """
        UPDATE notifications SET resolved_at = :now
        WHERE tenant_id = :t AND chain = :c AND (CAST(:code AS VARCHAR) IS NULL OR code = :code)
          AND resolved_at IS NULL AND acknowledged_at IS NULL
        """.trimIndent(),
    ).param("now", Timestamp.from(clock.instant()))
        .param("t", tenant)
        .param("c", chain)
        .param("code", code)
        .update()

    /** Chains starting with [prefix] that still have an open notification (to resolve what the cell no longer lists). */
    fun openChains(tenant: String, prefix: String): List<String> = jdbc.sql(
        """
        SELECT DISTINCT chain FROM notifications
        WHERE tenant_id = :t AND chain LIKE :p ESCAPE '!' AND acknowledged_at IS NULL AND resolved_at IS NULL
        """.trimIndent(),
    ).param("t", tenant)
        .param("p", prefix.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%")
        .query(String::class.java)
        .list()

    /** The signed-in user's notifications, newest first, 50 a page (`state` open or all; `cursor` from the last page). */
    fun list(s: Session, state: String?, cursor: String?): Map<String, Any?> {
        val families = check(s)
        if (state != null && state !in setOf("open", "all")) throw badRequest("INVALID_REQUEST", "state is open or all")
        val before = cursor?.let { c -> c.toLongOrNull()?.takeIf { it > 0 } ?: throw badRequest("INVALID_REQUEST", "cursor") }
        val rows =
            jdbc.sql(
                """
                $SELECT WHERE tenant_id = :t AND (user_id = :u OR role IN (:roles))
                  AND (:open = FALSE OR (acknowledged_at IS NULL AND resolved_at IS NULL))
                  AND (CAST(:before AS BIGINT) IS NULL OR seq < :before)
                ORDER BY seq DESC LIMIT 51
                """.trimIndent(),
            ).param("t", s.tenant)
                .param("u", s.userId)
                .param("roles", families)
                .param("open", state == "open")
                .param("before", before)
                .query { rs, _ -> rs.getLong("seq") to view(rs) }
                .list()
        return mapOf(
            "items" to rows.take(50).map { it.second },
            "next_cursor" to if (rows.size > 50) rows[49].first.toString() else null,
            "open" to count(s, families, critical = false),
        )
    }

    /** What the header shows, asked every few seconds: open, critical open, and the newest. */
    fun summary(s: Session): Map<String, Any?> {
        val families = check(s)
        val latest =
            jdbc.sql("SELECT max(seq) FROM notifications WHERE tenant_id = :t AND (user_id = :u OR role IN (:roles))")
                .param("t", s.tenant).param("u", s.userId).param("roles", families)
                .query { rs, _ -> rs.getObject(1)?.let { (it as Number).toLong() } }.single()
        return mapOf(
            "open" to count(s, families, critical = false),
            "critical" to count(s, families, critical = true),
            "latest" to latest?.toString(),
        )
    }

    /** One acknowledgement counts for the role and stops the chain's escalation; repeating it changes nothing. */
    fun acknowledge(s: Session, id: String, idempotencyKey: String): Map<String, Any?> {
        if (idempotencyKey.isBlank() || idempotencyKey.length > 128) throw badRequest("INVALID_REQUEST", "Idempotency-Key")
        val families = check(s)
        val now = Timestamp.from(clock.instant())
        return tx.execute {
            val row =
                jdbc.sql("$SELECT WHERE tenant_id = :t AND id = :id AND (user_id = :u OR role IN (:roles)) FOR UPDATE")
                    .param("t", s.tenant).param("id", id).param("u", s.userId).param("roles", families)
                    .query { rs, _ ->
                        Triple(rs.getString("chain"), rs.getTimestamp("ack_due_at") != null || rs.getInt("step") > 0, view(rs))
                    }
                    .optional()
                    .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND", "no such notification") }
            val (chain, escalates, current) = row
            if (current["state"] != "OPEN") return@execute current
            // In an escalation chain (NT-03) one acknowledgement stops every step; otherwise only this one.
            jdbc.sql(
                """
                UPDATE notifications SET acknowledged_at = :now, acknowledged_by = :u
                WHERE tenant_id = :t AND acknowledged_at IS NULL AND resolved_at IS NULL
                  AND (id = :id OR (:chained AND chain = :c AND (ack_due_at IS NOT NULL OR step > 0)))
                """.trimIndent(),
            ).param(
                "now",
                now,
            ).param("u", s.userId).param("t", s.tenant).param("id", id).param("chained", escalates).param("c", chain).update()
            audit.append(s.tenant, s.userId, s.roles, "notification.acknowledged", id, "OK")
            current + mapOf("state" to "ACKNOWLEDGED", "acknowledged_at" to now.toInstant().toString(), "acknowledged_by" to s.userId)
        }!!
    }

    /** Refuses a session the policy does not let in; returns the role families the user's notifications may be for. */
    private fun check(s: Session): List<String> {
        val d = policy.view(customRoles.user(s), "overview.view")
        if (!d.allow) throw refused(d)
        return (s.roles + s.roles.map { customRoles.baseOf(s.tenant, it) }).distinct()
    }

    private fun count(s: Session, families: List<String>, critical: Boolean): Int = jdbc.sql(
        """
        SELECT count(*) FROM notifications WHERE tenant_id = :t AND (user_id = :u OR role IN (:roles))
          AND acknowledged_at IS NULL AND resolved_at IS NULL AND (:crit = FALSE OR severity = 'CRITICAL')
        """.trimIndent(),
    ).param("t", s.tenant).param("u", s.userId).param("roles", families).param("crit", critical)
        .query(Int::class.java).single()

    private fun view(rs: ResultSet): Map<String, Any?> {
        val state =
            when {
                rs.getTimestamp("acknowledged_at") != null -> "ACKNOWLEDGED"
                rs.getTimestamp("resolved_at") != null -> "RESOLVED"
                else -> "OPEN"
            }
        return linkedMapOf<String, Any?>(
            "id" to rs.getString("id"),
            "code" to rs.getString("code"),
            "severity" to rs.getString("severity"),
            "for" to (rs.getString("role") ?: "you"),
            "object_id" to rs.getString("object_id"),
            "link" to rs.getString("link"),
            "state" to state,
            "step" to rs.getInt("step"),
            "created_at" to rs.getTimestamp("created_at").toInstant().toString(),
            "ack_due_at" to rs.getTimestamp("ack_due_at")?.toInstant()?.toString(),
            "acknowledged_at" to rs.getTimestamp("acknowledged_at")?.toInstant()?.toString(),
            "acknowledged_by" to rs.getString("acknowledged_by"),
        ).filterValues { it != null }
    }

    companion object {
        private const val SELECT =
            "SELECT id, seq, code, severity, user_id, role, object_id, link, chain, step, ack_due_at, created_at, " +
                "acknowledged_at, acknowledged_by, resolved_at FROM notifications"

        private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}
