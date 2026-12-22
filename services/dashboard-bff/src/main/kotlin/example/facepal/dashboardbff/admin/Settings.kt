package example.facepal.dashboardbff.admin

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.common.WorkCalendar
import example.facepal.crypto.VaultUnavailable
import example.facepal.dashboardbff.actions.Catalog
import example.facepal.dashboardbff.actions.DashboardAction
import example.facepal.dashboardbff.actions.GatewayCall
import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.actions.GatewayResult
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.signing.ActorHeaders
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Currency

/**
 * The bank's settings (AD-07, ADR-0045): name, time zone, currencies, business days, working
 * hours and holidays, and the two limits of ADR-0080 when the bank changes them.
 * Each approved change is a whole new version, never edited; `change_bank_settings` proposes
 * either every setting or `rollback_to` an earlier version, and a second administrator approves.
 * The target is always `settings`. The logo and masking rules are not settings (ADR-0045).
 *
 * An approved version is handed to the cell first (BR-13, ADR-0070): each service that counts
 * working time takes the calendar through gateway-v1, signed with this action's maker and
 * checker, and only then is the version in force here. A cell that does not answer is asked again.
 */
@Component
class Settings(
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val clock: Clock,
    private val headers: ActorHeaders,
    private val gateway: GatewayClient,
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
            val old = settingsOf(s.tenant, v) ?: throw badRequest("UNKNOWN_VERSION", "no such version")
            // Versions from before ADR-0070 have no working hours, and none are guessed for them.
            if (KEYS.any { it !in JSONObjectUtils.parse(old) }) {
                throw badRequest("VERSION_INCOMPLETE", "that version has no working hours; propose its values with them")
            }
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
                JSONObjectUtils.toJSONString((KEYS + LIMITS.keys.filter { it in params }).associateWith { params[it] })
            }
        KEYS.firstOrNull { JSONObjectUtils.parse(settings)[it] == null }?.let { return GatewayResult(400, "MISSING_PARAMETER:$it") }
        val approval = approvalOf(tenant, actionId) ?: return GatewayResult(409, "NOT_APPROVED")
        if (supersededBy(tenant, approval.at)) return GatewayResult(409, "SUPERSEDED")
        CLOCKS.forEach { c -> handOver(c, calendarJson(settings, approval.at), actionId, approval).let { if (!it.succeeded) return it } }
        val before = settingsOf(tenant, currentVersion(tenant))?.let(JSONObjectUtils::parse)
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
            if (from != null) "ROLLED_BACK" else "CHANGED",
            change = Change(before, JSONObjectUtils.parse(settings)),
        )
        return GatewayResult(204, null)
    }

    /** The working time in force; null while the bank has set none, and service levels run around the clock. */
    fun calendar(tenant: String): WorkCalendar? {
        val s = JSONObjectUtils.parse(settingsOf(tenant, currentVersion(tenant)) ?: return null)
        val opens = s["work_start"] as? String ?: return null
        val closes = s["work_end"] as? String ?: return null
        return WorkCalendar.of(s["time_zone"] as String, strings(s["business_days"]).orEmpty(), dates(s), opens, closes)
    }

    /** The bank's time zone, once it has set one. */
    fun zone(tenant: String): ZoneId? =
        settingsOf(tenant, currentVersion(tenant))?.let { JSONObjectUtils.parse(it)["time_zone"] as? String }?.let(ZoneId::of)

    /** One of [LIMITS] as the bank has set it, or the BRD's default. */
    fun number(tenant: String, key: String): Int =
        (settingsOf(tenant, currentVersion(tenant))?.let { JSONObjectUtils.parse(it)[key] } as? Number)?.toInt()
            ?: LIMITS.getValue(key).first

    private data class Approval(val maker: Triple<String, String, String>, val checker: Triple<String, String, String>, val at: Instant)

    private fun approvalOf(tenant: String, actionId: String): Approval? = jdbc.sql(
        """
        SELECT maker_id, maker_role, COALESCE(maker_base, maker_role), checker_id, checker_role, COALESCE(checker_base, checker_role),
               decided_at
        FROM actions WHERE tenant_id = :t AND id = :id AND checker_id IS NOT NULL
        """.trimIndent(),
    ).param("t", tenant).param("id", actionId)
        .query { rs, _ ->
            Approval(
                Triple(rs.getString(1), rs.getString(2), rs.getString(3)),
                Triple(rs.getString(4), rs.getString(5), rs.getString(6)),
                rs.getTimestamp(7).toInstant(),
            )
        }.optional().orElse(null)

    /** A version approved after [at] is already in force: this one, held up by a retry, comes too late. */
    private fun supersededBy(tenant: String, at: Instant): Boolean = jdbc.sql(
        """
        SELECT count(*) FROM bank_settings s JOIN actions a ON a.tenant_id = s.tenant_id AND a.id = s.action_id
        WHERE s.tenant_id = :t AND a.decided_at > :at
        """.trimIndent(),
    ).param("t", tenant).param("at", Timestamp.from(at)).query(Long::class.java).single() > 0

    /** gateway-v1 `BankCalendar`; the holidays' names stay here. */
    private fun calendarJson(settings: String, approvedAt: Instant): ByteArray {
        val s = JSONObjectUtils.parse(settings)
        val body = linkedMapOf<String, Any?>("approved_at" to approvedAt.toString())
        listOf("time_zone", "business_days").forEach { body[it] = s[it] }
        body["holidays"] = dates(s)
        listOf("work_start", "work_end").forEach { body[it] = s[it] }
        return JSONObjectUtils.toJSONString(body).toByteArray()
    }

    private fun handOver(clockName: String, body: ByteArray, actionId: String, a: Approval): GatewayResult = try {
        val op = Catalog.PUT_BANK_CALENDAR
        val actor = headers.actor(a.maker.first, a.maker.second, a.maker.third, op)
        val checker = headers.checker(a.checker.first, a.checker.second, a.checker.third, op, actionId, body)
        gateway.send(GatewayCall(op, "PUT", "/calendars/$clockName", body), actionId, actor, checker)
    } catch (e: VaultUnavailable) {
        GatewayResult(null, "SIGNING_UNAVAILABLE")
    }

    private fun dates(settings: Map<String, Any?>): List<String> =
        (settings["holidays"] as? List<*>).orEmpty().mapNotNull { (it as? Map<*, *>)?.get("date") as? String }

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
        p.keys.firstOrNull { it !in KEYS && it !in LIMITS }?.let { throw badRequest("UNKNOWN_PARAMETER:$it", "parameter not allowed") }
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
        listOf("work_start", "work_end").forEach { if ((p[it] as? String)?.matches(TIME) != true) invalid(it) }
        if (p["work_end"] as String <= p["work_start"] as String) invalid("work_end")
        LIMITS.forEach { (key, limit) ->
            val v = p[key] ?: return@forEach
            if (v !is Number || v.toDouble() != v.toInt().toDouble() || v.toInt() !in limit.second) invalid(key)
        }
    }

    private fun strings(v: Any?): List<String>? = (v as? List<*>)?.takeIf { l -> l.all { it is String } }?.map { it as String }

    companion object {
        const val TARGET = "settings"

        /** OV-02: until a bank sets its own. */
        val DEFAULT_ZONE: ZoneId = ZoneId.of("Asia/Hebron")
        private val KEYS = listOf("name", "time_zone", "currencies", "business_days", "holidays", "work_start", "work_end")

        /** BR-10 and BR-11 (ADR-0080): the default and what the bank may set; a version may leave them out. */
        const val UNMASKED_VIEWS = "unmasked_views_per_day"
        const val EXPORT_ROWS = "export_approval_rows"
        val LIMITS = mapOf(UNMASKED_VIEWS to (200 to 10..1_000), EXPORT_ROWS to (10_000 to 100..50_000))

        /** gateway-v1 `putBankCalendar` clocks: exceptions in the transaction engine, fraud alerts in the risk engine. */
        private val CLOCKS = listOf("exceptions", "fraud")
        private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
        private val DAYS = setOf("MON", "TUE", "WED", "THU", "FRI", "SAT", "SUN")
        private val ISO_4217 = Regex("^[A-Z]{3}$")
        private val TEXT = Regex("^[\\p{L}\\p{N}\\p{M} .,'&()/-]{1,80}$")
        private val DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
    }
}
