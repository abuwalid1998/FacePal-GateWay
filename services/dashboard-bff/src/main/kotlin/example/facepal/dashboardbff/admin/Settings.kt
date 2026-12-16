package example.facepal.dashboardbff.admin

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Currency

/**
 * The bank's settings (AD-07, ADR-0045): name, time zone, currencies, business days and holidays.
 * Each approved change is a whole new version, never edited; `change_bank_settings` proposes
 * either every setting or `rollback_to` an earlier version, and a second administrator approves.
 * The target is always `settings`. The logo and masking rules are not settings (ADR-0045).
 */
@Component
class Settings(
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
) : DashboardAction {
    override val names = setOf(Catalog.CHANGE_BANK_SETTINGS)

    fun read(s: Session): Map<String, Any?> {
        val user = customRoles.user(s)
        val d = policy.view(user, Users.VIEW)
        if (!d.allow) throw refused(d)
        val history =
            jdbc.sql(
                "SELECT version, settings, rolled_back_from, action_id, created_at FROM bank_settings WHERE tenant_id = :t ORDER BY version DESC LIMIT 50",
            ).param("t", s.tenant)
                .query { rs, _ ->
                    linkedMapOf<String, Any?>(
                        "version" to rs.getInt(1),
                        "settings" to JSONObjectUtils.parse(rs.getString(2)),
                        "rolled_back_from" to rs.getObject(3)?.let { (it as Number).toInt() },
                        "action_id" to rs.getString(4),
                        "created_at" to rs.getTimestamp(5).toInstant().toString(),
                    ).filterValues { it != null }
                }.list()
        return mapOf(
            "current" to history.firstOrNull(),
            "history" to history,
            "allowed_actions" to listOf(Catalog.CHANGE_BANK_SETTINGS).filter { policy.act(user, it).allow },
        )
    }

    override fun check(s: Session, action: String, target: String, params: Map<String, Any?>, reason: String) {
        if (target != TARGET) throw badRequest("INVALID_TARGET", "the target is \"settings\"")
        if (reason.isBlank() || reason.length > 500) throw badRequest("REASON_REQUIRED", "give a reason of up to 500 characters")
        if ("rollback_to" in params) {
            params.keys.firstOrNull { it != "rollback_to" }?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
            val v = version(params["rollback_to"]) ?: throw badRequest("INVALID_PARAMETER:rollback_to", "a version number")
            val current = currentVersion(s.tenant)
            if (v == current) throw badRequest("ALREADY_CURRENT", "that version is the one in force")
            if (settingsOf(s.tenant, v) == null) throw badRequest("UNKNOWN_VERSION", "no such version")
            return
        }
        validate(params)
    }

    override fun execute(tenant: String, action: String, actionId: String, target: String, params: Map<String, Any?>): GatewayResult {
        val done = jdbc.sql("SELECT count(*) FROM bank_settings WHERE tenant_id = :t AND action_id = :a")
            .param("t", tenant).param("a", actionId).query(Long::class.java).single()
        if (done > 0) return GatewayResult(204, null)
        val from = version(params["rollback_to"])
        val settings =
            if (from != null) {
                settingsOf(tenant, from) ?: return GatewayResult(404, "UNKNOWN_VERSION")
            } else {
                JSONObjectUtils.toJSONString(KEYS.associateWith { params[it] })
            }
        val version = currentVersion(tenant) + 1
        jdbc.sql(
            """
            INSERT INTO bank_settings (tenant_id, version, settings, rolled_back_from, action_id, created_at)
            VALUES (:t, :v, :s, :from, :a, :now)
            """.trimIndent(),
        ).param("t", tenant)
            .param("v", version)
            .param("s", settings)
            .param("from", from)
            .param("a", actionId)
            .param("now", Timestamp.from(clock.instant()))
            .update()
        audit.append(
            tenant,
            "system",
            emptyList(),
            "settings.changed",
            "v$version:$actionId",
            if (from !=
                null
            ) {
                "ROLLED_BACK"
            } else {
                "CHANGED"
            },
        )
        return GatewayResult(204, null)
    }

    private fun currentVersion(tenant: String): Int = jdbc.sql(
        "SELECT COALESCE(max(version), 0) FROM bank_settings WHERE tenant_id = :t",
    ).param("t", tenant).query(Int::class.java).single()

    private fun settingsOf(tenant: String, version: Int): String? =
        jdbc.sql("SELECT settings FROM bank_settings WHERE tenant_id = :t AND version = :v")
            .param("t", tenant).param("v", version).query(String::class.java).optional().orElse(null)

    private fun version(v: Any?): Int? = (v as? Number)?.takeIf {
        it.toDouble() == it.toLong().toDouble() && it.toLong() in 1..1_000_000
    }?.toInt()

    private fun validate(p: Map<String, Any?>) {
        p.keys.firstOrNull { it !in KEYS }?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
        KEYS.firstOrNull { it !in p }?.let { throw badRequest("MISSING_PARAMETER:$it", "every setting is sent, as a whole version") }
        fun invalid(key: String): Nothing = throw badRequest("INVALID_PARAMETER:$key", "see the settings page")

        val name = p["name"] as? String
        if (name == null || !TEXT.matches(name)) invalid("name")
        val zone = p["time_zone"] as? String
        if (zone == null || zone !in ZoneId.getAvailableZoneIds()) invalid("time_zone")
        val currencies = strings(p["currencies"])
        if (currencies == null ||
            currencies.size !in 1..10 ||
            currencies.toSet().size != currencies.size ||
            currencies.any { c -> !ISO_4217.matches(c) || Currency.getAvailableCurrencies().none { it.currencyCode == c } }
        ) {
            invalid("currencies")
        }
        val days = strings(p["business_days"])
        if (days == null || days.isEmpty() || days.toSet().size != days.size || days.any { it !in DAYS }) invalid("business_days")
        val holidays = p["holidays"] as? List<*> ?: invalid("holidays")
        if (holidays.size > 100) invalid("holidays")
        val dates =
            holidays.map { h ->
                val m = h as? Map<*, *> ?: invalid("holidays")
                if (m.keys != setOf("date", "name")) invalid("holidays")
                val n = m["name"] as? String
                if (n == null || !TEXT.matches(n)) invalid("holidays")
                try {
                    LocalDate.parse(m["date"] as? String ?: invalid("holidays"), DATE)
                } catch (e: DateTimeParseException) {
                    invalid("holidays")
                }
            }
        if (dates.toSet().size != dates.size) invalid("holidays")
    }

    private fun strings(v: Any?): List<String>? = (v as? List<*>)?.takeIf { l -> l.all { it is String } }?.map { it as String }

    companion object {
        const val TARGET = "settings"
        private val KEYS = listOf("name", "time_zone", "currencies", "business_days", "holidays")
        private val DAYS = setOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
        private val ISO_4217 = Regex("^[A-Z]{3}$")
        private val TEXT = Regex("^[\\p{L}\\p{N}\\p{M} .,'&()/-]{1,80}$")
        private val DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
    }
}
