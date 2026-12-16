package example.facepal.dashboardbff.notify

import example.facepal.dashboardbff.DashboardProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock

/**
 * NT-01 (ADR-0046): approvals and report completions, read from the BFF's own audit log every
 * second. An action waiting for a checker tells each checker role; what became of an action that
 * had a checker tells its maker; a finished report run tells the user who ran it. The cursor
 * starts at the end of the log (no history is replayed), moves with the notifications it made in
 * one transaction, and is locked while it moves, so one replica reads at a time.
 */
@Component
class AuditNotifier(
    private val props: DashboardProperties,
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val notifications: Notifications,
    private val clock: Clock,
) {
    private data class Entry(val position: Long, val userId: String, val event: String, val obj: String, val outcome: String)

    private data class Act(val maker: String, val checkers: List<String>)

    @Scheduled(fixedDelayString = "\${dashboard-bff.notify.every:PT1S}")
    fun tick() {
        repeat(MAX_BATCHES_PER_TICK) { if (read() < BATCH) return }
    }

    /** Reads what is new for this bank; returns how many entries were read. */
    fun read(): Int {
        val tenant = props.tenant
        jdbc.sql(
            """
            INSERT INTO notify_cursor (tenant_id, position, read_at)
            SELECT :t, COALESCE(max(position), 0), :now FROM audit_log WHERE tenant_id = :t
            ON CONFLICT (tenant_id) DO NOTHING
            """.trimIndent(),
        ).param("t", tenant).param("now", Timestamp.from(clock.instant())).update()
        return tx.execute {
            val from =
                jdbc.sql("SELECT position FROM notify_cursor WHERE tenant_id = :t FOR UPDATE SKIP LOCKED")
                    .param("t", tenant).query(Long::class.java).optional().orElse(null) ?: return@execute 0
            val batch =
                jdbc.sql(
                    """
                    SELECT position, user_id, event, object, outcome FROM audit_log
                    WHERE tenant_id = :t AND position > :p AND (event LIKE 'action.%' OR event = 'report.run')
                    ORDER BY position LIMIT :n
                    """.trimIndent(),
                ).param("t", tenant).param("p", from).param("n", BATCH)
                    .query { rs, _ -> Entry(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)) }
                    .list()
            if (batch.isEmpty()) return@execute 0
            batch.forEach { notify(tenant, it) }
            jdbc.sql("UPDATE notify_cursor SET position = :p, read_at = :now WHERE tenant_id = :t")
                .param("p", batch.last().position).param("now", Timestamp.from(clock.instant())).param("t", tenant).update()
            batch.size
        }!!
    }

    private fun notify(tenant: String, e: Entry) {
        val id = e.obj.substringAfterLast(':')
        if (e.event == "report.run") {
            if (e.outcome == "OK") {
                notifications.raise(
                    tenant,
                    NewNotification("report.ready", "NORMAL", Recipient.User(e.userId), id, "/reports/runs/$id", "report_run:$id"),
                )
            }
            return
        }
        val chain = "action:$id"
        val act = action(tenant, id) ?: return
        if (act.checkers.isEmpty()) return // nothing was waiting for anyone
        when (e.event) {
            "action.proposed" ->
                if (e.outcome == "PENDING") {
                    act.checkers.forEach { role ->
                        notifications.raise(tenant, NewNotification("action.pending", "NORMAL", Recipient.Role(role), id, APPROVALS, chain))
                    }
                }
            "action.approved", "action.cancelled" -> notifications.resolve(tenant, chain, "action.pending")
            "action.rejected", "action.returned", "action.expired" -> {
                notifications.resolve(tenant, chain, "action.pending")
                val code = "action." + e.event.substringAfter("action.")
                notifications.raise(tenant, NewNotification(code, "NORMAL", Recipient.User(act.maker), id, APPROVALS, chain))
            }
            "action.executed" -> {
                val done = e.outcome == "DONE"
                notifications.raise(
                    tenant,
                    NewNotification(
                        if (done) "action.done" else "action.failed",
                        if (done) "NORMAL" else "HIGH",
                        Recipient.User(act.maker),
                        id,
                        APPROVALS,
                        chain,
                    ),
                )
            }
        }
    }

    private fun action(tenant: String, id: String): Act? =
        jdbc.sql("SELECT maker_id, checkers FROM actions WHERE tenant_id = :t AND id = :id")
            .param("t", tenant).param("id", id)
            .query { rs, _ -> Act(rs.getString(1), rs.getString(2).split(',').filter { it.isNotBlank() }) }
            .optional().orElse(null)

    companion object {
        private const val BATCH = 500
        private const val MAX_BATCHES_PER_TICK = 10
        private const val APPROVALS = "/exceptions/approvals"
    }
}
