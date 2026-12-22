package example.facepal.dashboardbff.notify

import example.facepal.common.WorkCalendar
import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.actions.GatewayClient
import example.facepal.dashboardbff.actions.GatewayRead
import example.facepal.dashboardbff.admin.Maintenance
import example.facepal.dashboardbff.admin.Settings
import example.facepal.dashboardbff.reads.GatewayHealth
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * NT-01, NT-03 and IN-08 (ADR-0046): what the cell reports, read every 2 seconds through the
 * gateway-v1 reads the dashboard already makes. A new fraud alert tells FRA; each escalation the
 * risk engine makes tells the party it names. An exception the service-level table lists, and a
 * service Down outside a maintenance window, tell the first party and escalate, one step per
 * "acknowledge within" window, until someone acknowledges or the work starts. A window the BRD
 * gives in working time runs on the bank's calendar once it has one (BR-13, ADR-0070). A payment
 * held for a decision tells FRA, then FRM 15 minutes after the hold; a certificate that expires
 * tells ENG 30, 14 and 7 days before (IN-07). What the cell no longer lists is resolved, but only
 * when it answered and its list was read to the end.
 */
@Component
class CellNotifier(
    private val props: DashboardProperties,
    private val gateway: GatewayClient,
    private val health: GatewayHealth,
    private val maintenance: Maintenance,
    private val notifications: Notifications,
    private val jdbc: JdbcClient,
    private val clock: Clock,
    private val settings: Settings,
    @Value("\${dashboard-bff.notify.cell-enabled:true}") private val enabled: Boolean,
) {
    private val log = LoggerFactory.getLogger(CellNotifier::class.java)

    /** A row of the BRD's service-level table: the first party, then one list per escalation step. */
    data class Plan(
        val severity: String,
        val first: List<String>,
        val ack: Duration,
        val then: List<List<String>>,
        val clock: Counts = Counts.ALWAYS,
    )

    /** How "acknowledge within" runs: around the clock, in working time, or to the next business day's close. */
    enum class Counts { ALWAYS, WORKING, NEXT_BUSINESS_DAY }

    private fun Plan.ackDue(calendar: WorkCalendar?, from: Instant): Instant = when {
        clock == Counts.ALWAYS || calendar == null -> from.plus(ack)
        clock == Counts.WORKING -> calendar.plusWorking(from, ack)
        else -> calendar.endOfBusinessDay(from, 1)
    }

    @Scheduled(fixedDelayString = "\${dashboard-bff.notify.cell-every:PT2S}")
    fun tick() {
        if (!enabled) return
        poll()
    }

    @Scheduled(fixedDelayString = "\${dashboard-bff.notify.escalate-every:PT5S}")
    fun escalateTick() = escalate()

    fun poll() {
        val tenant = props.tenant
        fraudAlerts(tenant)
        holds(tenant)
        exceptions(tenant)
        integrations(tenant)
    }

    private fun fraudAlerts(tenant: String) {
        val page = pages("/fraud/alerts", emptyList()) ?: return
        val seen = mutableSetOf<String>()
        page.items.forEach { a ->
            val id = (a["id"] as? String)?.takeIf { ID.matches(it) } ?: return@forEach
            val chain = "fraud_alert:$id"
            seen += chain
            when (a["status"]) {
                "NEW" ->
                    notifications.raise(
                        tenant,
                        NewNotification("fraud_alert.new", PRIORITY[a["priority"]] ?: "NORMAL", Recipient.Role("FRA"), id, "/fraud", chain),
                    )
                "ESCALATED" -> {
                    val to = a["escalated_to"] as? String
                    val step = ESCALATED_TO[to] ?: return@forEach
                    notifications.raise(
                        tenant,
                        NewNotification("fraud_alert.escalated", "CRITICAL", Recipient.Role(to!!), id, "/fraud", chain, step),
                    )
                }
                else -> notifications.resolve(tenant, chain)
            }
        }
        if (page.whole) {
            notifications.openChains(tenant, "fraud_alert:").filter {
                it !in seen
            }.forEach { notifications.resolve(tenant, it) }
        }
    }

    /** FD-03: money waiting for the bank's decision. Deciding it takes it off the cell's list. */
    private fun holds(tenant: String) {
        val page = pages("/fraud/holds", emptyList()) ?: return
        val plan = PLANS.getValue("HELD")
        val seen = mutableSetOf<String>()
        page.items.forEach { h ->
            val id = (h["payment_id"] as? String)?.takeIf { ID.matches(it) } ?: return@forEach
            val chain = "hold:$id"
            seen += chain
            val due = plan.ackDue(null, instant(h["held_at"]) ?: clock.instant())
            plan.first.forEach { role ->
                notifications.raise(
                    tenant,
                    NewNotification("hold.raised", plan.severity, Recipient.Role(role), id, "/fraud", chain, 0, due),
                )
            }
        }
        if (page.whole) notifications.openChains(tenant, "hold:").filter { it !in seen }.forEach { notifications.resolve(tenant, it) }
    }

    private fun exceptions(tenant: String) {
        val query = listOf("type" to PLANS.keys.filter { it.startsWith("EX-") }.joinToString(","))
        val page = pages("/exceptions", query) ?: return
        val calendar = settings.calendar(tenant)
        val seen = mutableSetOf<String>()
        page.items.forEach { e ->
            val id = (e["id"] as? String)?.takeIf { ID.matches(it) } ?: return@forEach
            val type = e["type"] as? String
            val plan = PLANS[type] ?: return@forEach
            val chain = "exception:$type:$id"
            seen += chain
            if (e["status"] != "OPEN") {
                notifications.resolve(tenant, chain) // the work has started
                return@forEach
            }
            val raised = instant(e["raised_at"]) ?: clock.instant()
            plan.first.forEach { role ->
                notifications.raise(
                    tenant,
                    NewNotification(
                        "exception.raised",
                        plan.severity,
                        Recipient.Role(role),
                        id,
                        "/exceptions?type=$type",
                        chain,
                        0,
                        plan.ackDue(calendar, raised),
                    ),
                )
            }
        }
        if (page.whole) notifications.openChains(tenant, "exception:").filter { it !in seen }.forEach { notifications.resolve(tenant, it) }
    }

    private fun integrations(tenant: String) {
        val r = gateway.read("/integrations/status", emptyList())
        val answered = page(r, "integration status")
        val cell = answered?.items.orEmpty().filter { it["service"] != "gateway" }
        cell.forEach { item -> instant(item["certificate_expires_at"])?.let { expiring(tenant, "certificate", item["service"], it) } }
        if (answered != null) references(tenant, r.body?.get("expiries") as? List<*>)
        val windows = maintenance.active(tenant)
        val plan = PLANS.getValue("DOWN")
        (listOf(health.status()) + cell).forEach { item ->
            val service = (item["service"] as? String)?.takeIf { SERVICE.matches(it) } ?: return@forEach
            if (item["state"] != "DOWN" || service in windows) {
                // Back up, or inside a declared window (IN-08): nothing stays raised for it.
                notifications.openChains(tenant, "integration:$service:").forEach { notifications.resolve(tenant, it) }
                return@forEach
            }
            val since = instant(item["since"])
            val chain = "integration:$service:${since ?: "down"}"
            val due = plan.ackDue(null, clock.instant())
            plan.first.forEach { role ->
                notifications.raise(
                    tenant,
                    NewNotification("integration.down", plan.severity, Recipient.Role(role), service, "/integrations", chain, 0, due),
                )
            }
        }
    }

    /** IN-07 (ADR-0077): the keys and certificates the bank wrote down in its settings; one taken out ends its warnings. */
    private fun references(tenant: String, expiries: List<*>?) {
        val known = expiries.orEmpty().filterIsInstance<Map<*, *>>().mapNotNull { e -> instant(e["expires_at"])?.let { e["name"] to it } }
        known.forEach { (name, expires) -> expiring(tenant, "reference", name, expires) }
        notifications.openChains(tenant, "reference:").filter { chain -> known.none { (name, _) -> chain.startsWith("reference:$name:") } }
            .forEach { notifications.resolve(tenant, it) }
    }

    /** IN-07: 30, 14 and 7 days before [what] ([kind]) expires. A renewed one ends its warnings. */
    private fun expiring(tenant: String, kind: String, what: Any?, expires: Instant) {
        val service = (what as? String)?.takeIf { SERVICE.matches(it) } ?: return
        val now = clock.instant()
        val days = CERTIFICATE_DAYS.firstOrNull { !expires.isAfter(now.plus(Duration.ofDays(it))) }
        val chain = days?.let { "$kind:$service:${expires.epochSecond}:$it" }
        notifications.openChains(tenant, "$kind:$service:").filter { it != chain }.forEach { notifications.resolve(tenant, it) }
        if (chain == null) return
        val last = days == CERTIFICATE_DAYS.first()
        val plan = PLANS.getValue("CERTIFICATE")
        val severity = if (days == CERTIFICATE_DAYS.last()) "NORMAL" else plan.severity
        plan.first.forEach { role ->
            notifications.raise(
                tenant,
                NewNotification(
                    "$kind.days_$days",
                    severity,
                    Recipient.Role(role),
                    service,
                    "/integrations",
                    chain,
                    0,
                    if (last) plan.ackDue(settings.calendar(tenant), now) else null,
                ),
            )
        }
    }

    /** NT-03: a chain whose last step nobody acknowledged in time goes one step further. */
    fun escalate() {
        val tenant = props.tenant
        val now = clock.instant()
        val due =
            jdbc.sql(
                """
                SELECT DISTINCT n.chain, n.step, n.object_id, n.link, n.code FROM notifications n
                WHERE n.tenant_id = :t AND n.ack_due_at <= :now AND n.acknowledged_at IS NULL AND n.resolved_at IS NULL
                  AND NOT EXISTS (SELECT 1 FROM notifications m WHERE m.tenant_id = n.tenant_id AND m.chain = n.chain
                                  AND (m.step > n.step OR m.acknowledged_at IS NOT NULL))
                """.trimIndent(),
            ).param("t", tenant).param("now", Timestamp.from(now))
                .query { rs, _ -> listOf(rs.getString(1), rs.getInt(2).toString(), rs.getString(3), rs.getString(4), rs.getString(5)) }
                .list()
        due.forEach { (chain, stepText, objectId, link, code) ->
            val plan = planOf(chain) ?: return@forEach
            val step = stepText.toInt()
            val next = plan.then.getOrNull(step) ?: return@forEach
            val ackDue = if (step + 1 < plan.then.size) plan.ackDue(settings.calendar(tenant), now) else null
            val escalated = code.substringBefore('.') + ".escalated"
            next.forEach { to ->
                notifications.raise(
                    tenant,
                    NewNotification(escalated, "CRITICAL", Recipient.Role(to), objectId, link, chain, step + 1, ackDue),
                )
            }
        }
    }

    private fun planOf(chain: String): Plan? = when {
        chain.startsWith("exception:") -> PLANS[chain.split(':')[1]]
        chain.startsWith("integration:") -> PLANS["DOWN"]
        chain.startsWith("hold:") -> PLANS["HELD"]
        chain.startsWith("certificate:") || chain.startsWith("reference:") -> PLANS["CERTIFICATE"]
        else -> null
    }

    private data class Page(val items: List<Map<String, Any?>>, val whole: Boolean)

    /**
     * Every page of a list, up to [MAX_PAGES]; null when the first does not answer. Reading stops
     * at a page that does not answer, and what was read is then not the whole list.
     */
    private fun pages(path: String, query: List<Pair<String, String>>): Page? {
        val items = mutableListOf<Map<String, Any?>>()
        var cursor: String? = null
        repeat(MAX_PAGES) { n ->
            val r = gateway.read(path, query + listOfNotNull("limit" to PAGE_SIZE.toString(), cursor?.let { "cursor" to it }))
            val page = page(r, path) ?: return if (n == 0) null else Page(items, false)
            items += page.items
            cursor = r.body?.get("next_cursor") as? String ?: return Page(items, true)
        }
        log.warn("more than {} open items at {}; the rest wait for these", MAX_PAGES * PAGE_SIZE, path)
        return Page(items, false)
    }

    /** The listed items, or null when the cell did not answer (then nothing is resolved). */
    private fun page(r: GatewayRead, what: String): Page? {
        val items = r.body?.get("items") as? List<*>
        if (r.status == null || r.status !in 200..299 || items == null) {
            log.debug("no {} from the gateway ({}); notifications unchanged", what, r.status)
            return null
        }
        return Page(items.filterIsInstance<Map<String, Any?>>(), r.body["next_cursor"] == null)
    }

    private fun instant(v: Any?): Instant? = (v as? String)?.let {
        try {
            Instant.parse(it)
        } catch (e: DateTimeParseException) {
            null
        }
    }

    companion object {
        private val ID = Regex("^[A-Za-z0-9_-]{1,64}$")
        private val SERVICE = Regex("^[a-z_]{1,30}$")
        private val PRIORITY = mapOf("P1" to "CRITICAL", "P2" to "HIGH", "P3" to "NORMAL")

        /** The risk engine escalates fraud alerts (ADR-0041): FRM first, then the head of risk. */
        private val ESCALATED_TO = mapOf("FRM" to 1, "HEAD_OF_RISK" to 2)

        private const val PAGE_SIZE = 100
        private const val MAX_PAGES = 20

        /** IN-07's warnings, the most urgent first. */
        private val CERTIFICATE_DAYS = listOf(7L, 14L, 30L)

        /** The BRD's "Business rules and service levels" table, the rows the BFF escalates itself (ADR-0046). */
        val PLANS =
            mapOf(
                "EX-01" to Plan("CRITICAL", listOf("OPS"), Duration.ofMinutes(5), listOf(listOf("SUP"), listOf("IBURAQ_OPERATIONS"))),
                "EX-04" to Plan("HIGH", listOf("OPS"), Duration.ofMinutes(15), listOf(listOf("SUP"))),
                "EX-07" to Plan("HIGH", listOf("OPS"), Duration.ofHours(1), listOf(listOf("SUP"), listOf("FINANCE")), Counts.WORKING),
                "EX-08" to Plan("HIGH", listOf("OPS"), Duration.ofHours(4), listOf(listOf("SUP", "FRM")), Counts.WORKING),
                "HELD" to Plan("CRITICAL", listOf("FRA"), Duration.ofMinutes(15), listOf(listOf("FRM"))),
                "CERTIFICATE" to
                    Plan("HIGH", listOf("ENG"), Duration.ofDays(1), listOf(listOf("ENG_LEAD")), Counts.NEXT_BUSINESS_DAY),
                "DOWN" to Plan("CRITICAL", listOf("ENG", "ENG_ON_CALL"), Duration.ofMinutes(5), listOf(listOf("CIO"))),
            )
    }
}
