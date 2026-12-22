package example.facepal.dashboardbff.notify

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.admin.Users
import example.facepal.dashboardbff.admin.badRequest
import example.facepal.dashboardbff.admin.refused
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId

/**
 * One route: [recipient]'s notifications of at least [minSeverity] go to the bank's [reference] on
 * [channels]. Inside its quiet hours, if it has any, only critical ones go at once; the others
 * wait for [quietTo].
 */
data class Route(
    val recipient: String,
    val minSeverity: String,
    val channels: List<String>,
    val reference: String,
    val language: String,
    val quietFrom: LocalTime? = null,
    val quietTo: LocalTime? = null,
) {
    /** When a message of [severity] raised [now] may go out, in the bank's [zone]. */
    fun sendAt(severity: String, now: Instant, zone: ZoneId): Instant {
        if (quietFrom == null || quietTo == null || severity == "CRITICAL") return now
        val local = now.atZone(zone)
        val time = local.toLocalTime()
        val overnight = quietFrom > quietTo
        val quiet = if (overnight) time >= quietFrom || time < quietTo else time >= quietFrom && time < quietTo
        if (!quiet) return now
        val day = if (overnight && time >= quietFrom) local.toLocalDate().plusDays(1) else local.toLocalDate()
        return day.atTime(quietTo).atZone(zone).toInstant()
    }
}

/**
 * NT-02 (ADR-0046): routes to the bank's email, SMS and chat per role (or contact) and severity.
 * `change_notification_routes` (target `routes`) sends the whole table; a second administrator
 * approves; each change is a new version. A route names the bank's own list or rota, never a
 * person's address or number: the relay resolves it.
 */
@Component
class Routes(
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.CHANGE_NOTIFICATION_ROUTES)

    fun read(s: Session): Map<String, Any?> {
        val user = customRoles.user(s)
        val d = policy.view(user, Users.VIEW)
        if (!d.allow) throw refused(d)
        val history =
            jdbc.sql(
                "SELECT version, routes, action_id, created_at FROM notification_routes WHERE tenant_id = :t ORDER BY version DESC LIMIT 20",
            )
                .param("t", s.tenant)
                .query { rs, _ ->
                    linkedMapOf<String, Any?>(
                        "version" to rs.getInt(1),
                        "routes" to JSONObjectUtils.parse(rs.getString(2))["routes"],
                        "action_id" to rs.getString(3),
                        "created_at" to rs.getTimestamp(4).toInstant().toString(),
                    )
                }.list()
        return mapOf(
            "current" to history.firstOrNull(),
            "history" to history,
            "recipients" to RECIPIENTS,
            "allowed_actions" to listOf(Catalog.CHANGE_NOTIFICATION_ROUTES).filter { policy.act(user, it).allow },
        )
    }

    /** The routes in force for [recipient] that take a notification of [severity]. */
    fun of(tenant: String, recipient: String, severity: String): List<Route> {
        val json =
            jdbc.sql("SELECT routes FROM notification_routes WHERE tenant_id = :t ORDER BY version DESC LIMIT 1")
                .param("t", tenant).query(String::class.java).optional().orElse(null) ?: return emptyList()
        val rank = SEVERITIES.indexOf(severity)
        return parse(JSONObjectUtils.parse(json)["routes"]).orEmpty().filter {
            it.recipient == recipient &&
                SEVERITIES.indexOf(it.minSeverity) <= rank
        }
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (target != TARGET) throw badRequest("INVALID_TARGET", "the target is \"routes\"")
        if (reason.isBlank() || reason.length > 500) throw badRequest("REASON_REQUIRED", "give a reason of up to 500 characters")
        params.keys.firstOrNull { it != "routes" }?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        val routes = parse(params["routes"]) ?: throw badRequest("INVALID_PARAMETER:routes", "see the routes form")
        if (routes.size > 50 || routes.toSet().size != routes.size) throw badRequest("INVALID_PARAMETER:routes", "at most 50, each once")
    }

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val done = jdbc.sql("SELECT count(*) FROM notification_routes WHERE tenant_id = :t AND action_id = :a")
            .param("t", tenant).param("a", actionId).query(Long::class.java).single()
        if (done > 0) return GatewayResult(204, null)
        val routes = parse(params["routes"]) ?: return GatewayResult(400, "INVALID_PARAMETER:routes")
        val version =
            jdbc.sql("SELECT COALESCE(max(version), 0) FROM notification_routes WHERE tenant_id = :t")
                .param("t", tenant).query(Int::class.java).single() + 1
        val json =
            JSONObjectUtils.toJSONString(
                mapOf(
                    "routes" to
                        routes.map {
                            mapOf(
                                "recipient" to it.recipient,
                                "min_severity" to it.minSeverity,
                                "channels" to it.channels,
                                "reference" to it.reference,
                                "language" to it.language,
                                "quiet_from" to it.quietFrom?.toString(),
                                "quiet_to" to it.quietTo?.toString(),
                            ).filterValues { v -> v != null }
                        },
                ),
            )
        val before =
            jdbc.sql("SELECT routes FROM notification_routes WHERE tenant_id = :t AND version = :v")
                .param("t", tenant).param("v", version - 1).query(String::class.java).optional().orElse(null)
        jdbc.sql("INSERT INTO notification_routes (tenant_id, version, routes, action_id, created_at) VALUES (:t, :v, :r, :a, :now)")
            .param("t", tenant).param("v", version).param("r", json).param("a", actionId).param("now", Timestamp.from(clock.instant()))
            .update()
        val change = Change(before?.let(JSONObjectUtils::parse), JSONObjectUtils.parse(json))
        audit.append(tenant, "system", emptyList(), "notification_routes.changed", "v$version:$actionId", "CHANGED", change = change)
        return GatewayResult(204, null)
    }

    /** The routes, or null when any is malformed. */
    private fun parse(v: Any?): List<Route>? {
        val list = v as? List<*> ?: return null
        if (list.isEmpty()) return null
        return list.map { item ->
            val m = item as? Map<*, *> ?: return null
            if (m.keys != KEYS && m.keys != KEYS + QUIET) return null
            val recipient = (m["recipient"] as? String)?.takeIf { it in RECIPIENTS } ?: return null
            val min = (m["min_severity"] as? String)?.takeIf { it in SEVERITIES } ?: return null
            val channels =
                (m["channels"] as? List<*>)?.takeIf { c -> c.isNotEmpty() && c.all { it in CHANNELS } && c.toSet().size == c.size }
                    ?: return null
            val reference = (m["reference"] as? String)?.takeIf { REFERENCE.matches(it) && !it.all(Char::isDigit) } ?: return null
            val language = (m["language"] as? String)?.takeIf { it == "en" || it == "ar" } ?: return null
            val quiet = QUIET.map { k ->
                if (k in
                    m
                ) {
                    (m[k] as? String)?.takeIf { TIME.matches(it) }?.let(LocalTime::parse) ?: return null
                } else {
                    null
                }
            }
            if (quiet[0] != null && quiet[0] == quiet[1]) return null
            Route(recipient, min, channels.map { it as String }, reference, language, quiet[0], quiet[1])
        }
    }

    companion object {
        const val TARGET = "routes"
        val SEVERITIES = listOf("NORMAL", "HIGH", "CRITICAL")
        private val CHANNELS = setOf("EMAIL", "SMS", "CHAT")
        private val KEYS = setOf("recipient", "min_severity", "channels", "reference", "language")
        private val QUIET = listOf("quiet_from", "quiet_to")
        private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")

        /** A list or rota name the relay resolves: no '@' or '+', and not only digits, so never an address or a number. */
        private val REFERENCE = Regex("^[A-Za-z0-9._-]{1,64}$")

        /** The BRD's eleven roles and the parties outside the dashboard that escalations reach (ADR-0046). */
        val RECIPIENTS =
            listOf("ADM", "VWR", "OPS", "SUP", "FRA", "FRM", "CMP", "CSA", "ENG", "AUD", "EXE") +
                listOf("HEAD_OF_RISK", "IBURAQ_OPERATIONS", "FINANCE", "CIO", "ENG_ON_CALL", "ENG_LEAD")
    }
}
