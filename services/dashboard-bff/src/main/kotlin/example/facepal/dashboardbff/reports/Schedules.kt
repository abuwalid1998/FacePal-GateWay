package example.facepal.dashboardbff.reports

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.admin.KeycloakAdmin
import example.facepal.dashboardbff.admin.KeycloakUnavailable
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.admin.UserRoles
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.notify.NewNotification
import example.facepal.dashboardbff.notify.Notifications
import example.facepal.dashboardbff.notify.Recipient
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.policy.PolicyUser
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * When a report runs, over which days, as which file, and for whom. [weekday] is 1 (Monday) to 7,
 * for `weekly`; [monthDay] 1 to 28, for `monthly`. [recipients] are standard roles.
 */
data class ScheduleRequest(
    val reportId: String,
    val frequency: String,
    val time: String,
    val period: String,
    val format: String,
    val language: String,
    val customId: String? = null,
    val weekday: Int? = null,
    val monthDay: Int? = null,
    val merchantId: String? = null,
    val recipients: List<String> = emptyList(),
    val sftp: Boolean = false,
) {
    /** The first due time after [after], on the bank's clock. */
    fun next(after: Instant, zone: ZoneId): Instant {
        val at = LocalTime.parse(time)
        var day = after.atZone(zone).toLocalDate()
        while (true) {
            val due = day.atTime(at).atZone(zone).toInstant()
            if (due.isAfter(after) && falls(day)) return due
            day = day.plusDays(1)
        }
    }

    private fun falls(day: LocalDate) = when (frequency) {
        "weekly" -> day.dayOfWeek == DayOfWeek.of(weekday!!)
        "monthly" -> day.dayOfMonth == monthDay
        else -> true
    }

    /** The days a run due on [day] covers. */
    fun days(day: LocalDate): Pair<LocalDate, LocalDate> = when (period) {
        "last_7_days" -> day.minusDays(7) to day.minusDays(1)
        "previous_month" -> day.minusMonths(1).let { it.withDayOfMonth(1) to it.with(TemporalAdjusters.lastDayOfMonth()) }
        else -> day.minusDays(1) to day.minusDays(1)
    }
}

/**
 * Scheduled reports (RP-F2, ADR-0074). A schedule belongs to one user and does what that user could
 * do by hand: before every run it reads the owner's roles from the bank's sign-on, and it stops for
 * good when the account is off or no longer has the report. The run is the owner's, watermarked in
 * their name. Everyone holding a recipient role gets a notification with a link, and by email
 * where the bank's notification routes say so; the file itself leaves only by SFTP, to the bank.
 * What does not answer is asked again for [GIVE_UP]; then this run is given up and the next one stands.
 */
@Component
class Schedules(
    private val reports: Reports,
    private val custom: CustomReports,
    private val sftp: BankSftp,
    private val keycloak: KeycloakAdmin,
    private val customRoles: CustomRoles,
    private val policy: Policy,
    private val settings: Settings,
    private val approvals: ExportApprovals,
    private val notifications: Notifications,
    private val audit: AuditLog,
    private val jdbc: JdbcClient,
    private val mapper: ObjectMapper,
    private val props: DashboardProperties,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(Schedules::class.java)

    private class Row(val id: String, val owner: String, val request: ScheduleRequest, val due: Instant, val attempts: Int)

    /** What the form offers for [reportId]: the roles that may read it, the bank's clock, and whether SFTP is set up. */
    fun options(s: Session, reportId: String): Map<String, Any?> {
        val def = reports.runnable(s, reportId)
        return mapOf(
            "recipients" to CustomRoles.STANDARD.filter { mayRead(it, def) }.sorted(),
            "sftp" to sftp.configured,
            "time_zone" to zone(s.tenant).id,
        )
    }

    fun list(s: Session): Map<String, Any?> = mapOf(
        "items" to
            jdbc.sql("$SELECT WHERE tenant_id = :t AND owner_id = :u AND status <> 'DELETED' ORDER BY created_at DESC, id")
                .param("t", s.tenant).param("u", s.userId).query { rs, _ -> view(rs) }.list(),
    )

    fun create(s: Session, idempotencyKey: String, req: ScheduleRequest): Map<String, Any?> {
        val def = reports.runnable(s, req.reportId)
        check(s, def, req)
        val id = "rps_" + sha256("${s.tenant}\u0000${s.userId}\u0000$idempotencyKey").take(24)
        val json = mapper.writeValueAsString(req)
        val now = clock.instant()
        find(s, id)?.let { (stored, view) ->
            if (stored !=
                json
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
            }
            return view
        }
        val active =
            jdbc.sql("SELECT count(*) FROM report_schedules WHERE tenant_id = :t AND owner_id = :u AND status = 'ACTIVE'")
                .param("t", s.tenant).param("u", s.userId).query(Int::class.java).single()
        if (active >= MAX) throw ApiProblem(HttpStatus.CONFLICT, "TOO_MANY_SCHEDULES", "at most $MAX; delete one first")
        val added =
            jdbc.sql(
                """
                INSERT INTO report_schedules (tenant_id, id, owner_id, report_id, definition, next_at, retry_at, created_at)
                VALUES (:t, :id, :u, :r, :d, :next, :next, :now) ON CONFLICT (tenant_id, id) DO NOTHING
                """.trimIndent(),
            ).param("t", s.tenant).param("id", id).param("u", s.userId).param("r", def.id).param("d", json)
                .param("next", Timestamp.from(req.next(now, zone(s.tenant)))).param("now", Timestamp.from(now)).update()
        if (added == 1) {
            val what = mapOf("frequency" to req.frequency, "time" to req.time, "recipients" to req.recipients, "sftp" to req.sftp)
            audit.append(s.tenant, s.userId, s.roles, "report.schedule.created", "${def.id}:$id", "OK", change = Change(null, what))
        }
        return find(s, id)!!.second
    }

    fun delete(s: Session, id: String) {
        val gone =
            jdbc.sql(
                "UPDATE report_schedules SET status = 'DELETED' WHERE tenant_id = :t AND owner_id = :u AND id = :id AND status <> 'DELETED'",
            )
                .param("t", s.tenant).param("u", s.userId).param("id", id).update()
        if (gone == 0) throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such schedule")
        audit.append(s.tenant, s.userId, s.roles, "report.schedule.deleted", id, "OK")
    }

    private fun check(s: Session, def: ReportDef, r: ScheduleRequest) {
        if (r.frequency !in setOf("daily", "weekly", "monthly")) bad("frequency is daily, weekly or monthly")
        if ((r.frequency == "weekly") != (r.weekday != null) ||
            r.weekday?.let { it !in 1..7 } == true
        ) {
            bad("weekday is 1 to 7, for weekly only")
        }
        if ((r.frequency == "monthly") != (r.monthDay != null) || r.monthDay?.let { it !in 1..28 } == true) {
            bad("month_day is 1 to 28, for monthly only")
        }
        if (!TIME.matches(r.time)) bad("time is like 07:30")
        if (r.period !in
            setOf("previous_day", "last_7_days", "previous_month")
        ) {
            bad("period is previous_day, last_7_days or previous_month")
        }
        if (r.format !in Reports.FORMATS) bad("format is csv, xlsx or pdf")
        if (r.language !in ReportLabels.LANGUAGES) bad("language is en or ar")
        // The same rules as a run by hand, on any day.
        Reports.params(RunRequest(def.id, "2026-01-01", "2026-01-01", merchantId = r.merchantId), zone(s.tenant))
        r.customId?.let {
            if (custom.find(s.tenant, s.userId, it).reportId !=
                def.id
            ) {
                bad("that custom report is made from another report")
            }
        }
        if (r.recipients.toSet().size != r.recipients.size) bad("a role is named once")
        r.recipients.forEach { role ->
            if (role !in CustomRoles.STANDARD || !mayRead(role, def)) {
                throw ApiProblem(HttpStatus.BAD_REQUEST, "RECIPIENT_NOT_PERMITTED:$role", "that role may not read this report")
            }
        }
        if (r.sftp) approvals.permitted(s)
        if (r.sftp && !sftp.configured) throw ApiProblem(HttpStatus.CONFLICT, "SFTP_NOT_CONFIGURED", "the bank has no SFTP server set up")
    }

    private fun mayRead(role: String, def: ReportDef) = policy.view(PolicyUser("recipient", listOf(role)), def.permission).allow

    // ---- running --------------------------------------------------------------------------------

    @Scheduled(fixedDelayString = "\${dashboard-bff.reports.every:PT30S}")
    fun tick() {
        generateSequence { runNext() }.take(PER_TICK).takeWhile { it }.count()
        generateSequence { sendNext() }.take(PER_TICK).takeWhile { it }.count()
    }

    /** Runs the schedule that has waited longest; false when none is due. */
    fun runNext(): Boolean {
        val now = clock.instant()
        val row =
            jdbc.sql(
                """
                UPDATE report_schedules SET claimed_until = :until
                WHERE tenant_id = :t AND id = (
                    SELECT id FROM report_schedules
                    WHERE tenant_id = :t AND status = 'ACTIVE' AND retry_at <= :now AND (claimed_until IS NULL OR claimed_until < :now)
                    ORDER BY retry_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING id, owner_id, definition, next_at, attempts
                """.trimIndent(),
            ).param("until", Timestamp.from(now.plus(CLAIM))).param("t", props.tenant).param("now", Timestamp.from(now))
                .query { rs, _ ->
                    Row(rs.getString(1), rs.getString(2), mapper.readValue(rs.getString(3)), rs.getTimestamp(4).toInstant(), rs.getInt(5))
                }.optional().orElse(null) ?: return false
        try {
            run(row)
        } catch (e: KeycloakUnavailable) {
            retry(row, "KEYCLOAK_UNAVAILABLE")
        } catch (e: ApiProblem) {
            when {
                e.status == HttpStatus.FORBIDDEN || e.status == HttpStatus.NOT_FOUND -> stop(row, e.code)
                e.status.is5xxServerError -> retry(row, e.code)
                else -> giveUp(row, e.code)
            }
        }
        return true
    }

    private fun run(row: Row) {
        val r = row.request
        val owner = owner(row.owner) ?: return stop(row, "OWNER_DISABLED")
        val zone = zone(props.tenant)
        val (from, to) = r.days(row.due.atZone(zone).toLocalDate())
        val request = RunRequest(r.reportId, from.toString(), to.toString(), zone.id, r.merchantId, r.customId)
        val run = reports.make(owner, "schedule\u0000${row.id}\u0000${row.due.epochSecond}", request)
        reports.stored(run, r.format, r.language)
        r.recipients.forEach { role ->
            jdbc.sql("INSERT INTO report_run_readers (run_id, role) VALUES (:id, :r) ON CONFLICT DO NOTHING")
                .param("id", run.id).param("r", role).update()
            notifications.raise(
                props.tenant,
                NewNotification(
                    "report.scheduled",
                    "NORMAL",
                    Recipient.Role(role),
                    run.id,
                    "/reports/runs/${run.id}",
                    "report_run:${run.id}",
                ),
            )
        }
        // BR-11 (ADR-0080): nobody approves a file at night, so a large one waits on the page for a person.
        val export = if (r.sftp) approvals.state(owner, run.id, run.rowCount) else ""
        if (export == "needs_approval" || export == "denied") {
            val code = if (export == "denied") "NOT_PERMITTED" else ExportApprovals.NEEDS_APPROVAL
            audit.append(props.tenant, "system", emptyList(), "report.not_delivered", "${run.reportId}:${run.id}", code)
            tell(row, if (export == "denied") "report.not_delivered" else "report.needs_approval", "report_run:${run.id}", run.id)
        } else if (r.sftp) {
            jdbc.sql(
                """
                INSERT INTO report_deliveries (run_id, tenant_id, owner_id, format, language, next_at, created_at)
                VALUES (:id, :t, :u, :f, :l, :now, :now) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", run.id).param("t", props.tenant).param("u", row.owner).param("f", r.format).param("l", r.language)
                .param("now", Timestamp.from(clock.instant())).update()
        }
        moveOn(row, run.id, "OK")
    }

    /** The owner as they are now: their roles from the bank's sign-on, not those they had when they last signed in. */
    private fun owner(id: String): Session? {
        val user = keycloak.user(id)?.takeIf { it.enabled } ?: return null
        val known = CustomRoles.STANDARD + customRoles.forTenant(props.tenant).keys
        val roles = (keycloak.realmRoles(id).orEmpty() + keycloak.groups(id).orEmpty().mapNotNull(UserRoles::role)).filter { it in known }
        return Session(props.tenant, id, user.name.ifBlank { user.username }, roles.distinct().sorted(), false, "", clock.instant())
    }

    private fun retry(row: Row, code: String) {
        val now = clock.instant()
        if (Duration.between(row.due, now) >= GIVE_UP) return giveUp(row, code)
        val wait = Duration.ofMinutes(1L shl row.attempts.coerceAtMost(4))
        jdbc.sql(
            """
            UPDATE report_schedules SET attempts = attempts + 1, retry_at = :at, last_outcome = :o, claimed_until = NULL
            WHERE tenant_id = :t AND id = :id
            """.trimIndent(),
        ).param("at", Timestamp.from(now.plus(wait))).param("o", code).param("t", props.tenant).param("id", row.id).update()
    }

    private fun giveUp(row: Row, code: String) {
        log.warn("scheduled report {} given up: {}", row.id, code)
        audit.append(props.tenant, "system", emptyList(), "report.schedule.failed", "${row.request.reportId}:${row.id}", code)
        tell(row, "report.schedule_failed", "schedule:${row.id}:${row.due.epochSecond}")
        moveOn(row, null, code)
    }

    /** After the run due at [Row.due] comes the next one after it: a long outage is caught up run by run. */
    private fun moveOn(row: Row, runId: String?, outcome: String) {
        jdbc.sql(
            """
            UPDATE report_schedules SET next_at = :next, retry_at = :next, attempts = 0, claimed_until = NULL, last_due_at = :due,
                   last_run_id = :run, last_outcome = :o
            WHERE tenant_id = :t AND id = :id
            """.trimIndent(),
        ).param("next", Timestamp.from(row.request.next(row.due, zone(props.tenant)))).param("due", Timestamp.from(row.due))
            .param("run", runId).param("o", outcome).param("t", props.tenant).param("id", row.id).update()
    }

    private fun stop(row: Row, code: String) {
        jdbc.sql(
            """
            UPDATE report_schedules SET status = 'STOPPED', stop_reason = :c, claimed_until = NULL
            WHERE tenant_id = :t AND id = :id AND status = 'ACTIVE'
            """.trimIndent(),
        ).param("c", code).param("t", props.tenant).param("id", row.id).update()
        audit.append(props.tenant, "system", emptyList(), "report.schedule.stopped", "${row.request.reportId}:${row.id}", code)
        tell(row, "report.schedule_stopped", "schedule:${row.id}")
    }

    private fun tell(row: Row, code: String, chain: String, about: String = row.id) {
        notifications.raise(props.tenant, NewNotification(code, "NORMAL", Recipient.User(row.owner), about, "/reports", chain))
    }

    // ---- SFTP -----------------------------------------------------------------------------------

    /** Sends the file that has waited longest; false when none is due. */
    fun sendNext(): Boolean {
        val now = clock.instant()

        class Delivery(val run: String, val owner: String, val format: String, val language: String, val attempts: Int, val since: Instant)
        val d =
            jdbc.sql(
                """
                UPDATE report_deliveries SET next_at = :until, attempts = attempts + 1
                WHERE (run_id, format, language) = (
                    SELECT run_id, format, language FROM report_deliveries
                    WHERE tenant_id = :t AND status = 'PENDING' AND next_at <= :now ORDER BY next_at LIMIT 1 FOR UPDATE SKIP LOCKED)
                RETURNING run_id, owner_id, format, language, attempts, created_at
                """.trimIndent(),
            ).param("until", Timestamp.from(now.plus(CLAIM))).param("t", props.tenant).param("now", Timestamp.from(now))
                .query { rs, _ ->
                    Delivery(
                        rs.getString(1),
                        rs.getString(2),
                        rs.getString(3),
                        rs.getString(4),
                        rs.getInt(5),
                        rs.getTimestamp(6).toInstant(),
                    )
                }.optional().orElse(null) ?: return false
        val run = reports.byId(props.tenant, d.run) ?: return true
        val sent =
            try {
                val file = reports.stored(run, d.format, d.language)
                sftp.put(file.name, file.bytes, file.sha256)
                true
            } catch (e: Exception) {
                log.warn("report {} not delivered by SFTP: {}", d.run, e.message?.take(120) ?: e.javaClass.simpleName)
                false
            }
        val over = !sent && Duration.between(d.since, now) >= Duration.ofDays(1)
        jdbc.sql(
            """
            UPDATE report_deliveries SET status = :s, sent_at = :sent, next_at = :next
            WHERE run_id = :r AND format = :f AND language = :l
            """.trimIndent(),
        ).param(
            "s",
            if (sent) {
                "SENT"
            } else if (over) {
                "FAILED"
            } else {
                "PENDING"
            },
        )
            .param("sent", if (sent) Timestamp.from(clock.instant()) else null)
            .param("next", Timestamp.from(now.plus(Duration.ofMinutes(1L shl (d.attempts - 1).coerceIn(0, 5)))))
            .param("r", d.run).param("f", d.format).param("l", d.language).update()
        if (sent || over) {
            audit.append(
                props.tenant,
                "system",
                emptyList(),
                "report.sent",
                "${run.reportId}:${d.run}",
                if (sent) "OK" else "NOT_DELIVERED",
            )
        }
        if (over) {
            notifications.raise(
                props.tenant,
                NewNotification(
                    "report.not_delivered",
                    "NORMAL",
                    Recipient.User(d.owner),
                    d.run,
                    "/reports/runs/${d.run}",
                    "report_sftp:${d.run}",
                ),
            )
        }
        return true
    }

    // ---- helpers --------------------------------------------------------------------------------

    private fun zone(tenant: String): ZoneId = settings.zone(tenant) ?: Settings.DEFAULT_ZONE

    private fun find(s: Session, id: String): Pair<String, Map<String, Any?>>? =
        jdbc.sql("$SELECT WHERE tenant_id = :t AND owner_id = :u AND id = :id").param("t", s.tenant).param("u", s.userId).param("id", id)
            .query { rs, _ -> rs.getString("definition") to view(rs) }.optional().orElse(null)

    private fun view(rs: ResultSet): Map<String, Any?> = linkedMapOf<String, Any?>("id" to rs.getString("id")) +
        mapper.readValue<Map<String, Any?>>(rs.getString("definition")) +
        mapOf(
            "custom_name" to rs.getString("custom_name"),
            "status" to rs.getString("status"),
            "stop_reason" to rs.getString("stop_reason"),
            "next_at" to rs.getTimestamp("next_at").toInstant().toString(),
            "last_due_at" to rs.getTimestamp("last_due_at")?.toInstant()?.toString(),
            "last_run_id" to rs.getString("last_run_id"),
            "last_outcome" to rs.getString("last_outcome"),
        )

    private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

    companion object {
        const val MAX = 20
        private const val PER_TICK = 20
        private val CLAIM = Duration.ofMinutes(5)
        val GIVE_UP: Duration = Duration.ofHours(6)
        private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
        private const val SELECT =
            "SELECT id, definition, status, stop_reason, next_at, last_due_at, last_run_id, last_outcome, created_at, " +
                "(SELECT c.name FROM custom_reports c WHERE c.tenant_id = report_schedules.tenant_id " +
                "AND c.id = CAST(report_schedules.definition AS jsonb) ->> 'custom_id') AS custom_name FROM report_schedules"
    }
}
