package example.facepal.dashboardbff.admin

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The audit log on screen (AD-05, ADR-0045): newest first, 50 at a time, by event, user and time.
 * Reading it is itself an entry. Entries hold IDs and codes only; the hashes stay behind
 * `GET /api/audit/verify`.
 */
@Component
class AuditReads(private val customRoles: CustomRoles, private val policy: Policy, private val audit: AuditLog) {
    fun search(s: Session, query: Map<String, String?>): Map<String, Any?> {
        val d = policy.view(customRoles.user(s), "admin.audit_log")
        if (!d.allow) throw refused(d)
        val event = query["event"]?.takeIf { it.isNotEmpty() }?.also { check(EVENT.matches(it)) }
        val user = query["user"]?.takeIf { it.isNotEmpty() }?.also { check(USER.matches(it)) }
        val before = query["cursor"]?.takeIf { it.isNotEmpty() }?.let { it.toLongOrNull()?.takeIf { p -> p > 0 } ?: invalid() }
        val rows = audit.search(s.tenant, event, user, instant(query["from"]), instant(query["to"]), before, PAGE)
        audit.append(s.tenant, s.userId, s.roles, "audit.read", "audit_log", "OK")
        return mapOf(
            "items" to rows.map {
                linkedMapOf(
                    "position" to it.position,
                    "id" to it.id,
                    "at" to it.at.toString(),
                    "user_id" to it.userId,
                    "roles" to it.roles,
                    "event" to it.event,
                    "object" to it.obj,
                    "outcome" to it.outcome,
                    "unmasked" to it.unmasked,
                    "trace_id" to it.traceId,
                    "client_ip" to it.clientIp,
                    "change" to it.change?.let(JSONObjectUtils::parse),
                ).filterValues { v -> v != null }
            },
            "next_cursor" to if (rows.size == PAGE) rows.last().position.toString() else null,
        ).filterValues { it != null }
    }

    private fun check(ok: Boolean) {
        if (!ok) invalid()
    }

    private fun invalid(): Nothing = throw badRequest("INVALID_REQUEST", "event, user, from, to (ISO 8601) and cursor")

    private fun instant(v: String?): Instant? = v?.takeIf { it.isNotEmpty() }?.let {
        try {
            Instant.parse(it)
        } catch (e: DateTimeParseException) {
            invalid()
        }
    }

    companion object {
        private const val PAGE = 50
        private val EVENT = Regex("^[a-z_.]{1,40}$")
        private val USER = Regex("^[A-Za-z0-9_.@-]{1,80}$")
    }
}
