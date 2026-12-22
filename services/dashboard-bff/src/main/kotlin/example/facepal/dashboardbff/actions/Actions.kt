package example.facepal.dashboardbff.actions

import com.nimbusds.jose.util.JSONObjectUtils
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.dashboardbff.auth.Session
import example.facepal.dashboardbff.policy.CustomRoles
import example.facepal.dashboardbff.policy.Policy
import example.facepal.dashboardbff.signing.ActorHeaders
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

data class ProposeRequest(val action: String, val target: String, val params: Map<String, Any?>? = null, val reason: String)

data class ActionView(
    val id: String,
    val action: String,
    val target: String,
    val params: Map<String, Any?>,
    val reason: String,
    val makerId: String,
    val makerRole: String,
    val makerBase: String,
    val status: String,
    val checkers: List<String>,
    val movesMoney: Boolean,
    val expiresAt: Instant?,
    val checkerId: String?,
    val checkerRole: String?,
    val checkerBase: String?,
    val decisionNote: String?,
    val resultStatus: Int?,
    val resultCode: String?,
    val createdAt: Instant,
    /** In lists only: whether the reader may approve, reject or send back this PENDING action (RS-05). */
    val mayDecide: Boolean? = null,
)

data class BulkResult(val id: String, val status: String?, val code: String?)

/**
 * Maker-checker (BR-09, BRD 'Approval (maker-checker) rules', ADR-0026). The policy says who may
 * make and who may check each action; this class keeps the states:
 *
 *   PENDING -> EXECUTING (approved) -> DONE | FAILED
 *   PENDING -> REJECTED | RETURNED (by a checker) | CANCELLED (by the maker) | EXPIRED
 *
 * An action without a checker goes straight to EXECUTING. The action ID is derived from the
 * maker's Idempotency-Key and is the Idempotency-Key sent to the gateway, so a repeated request,
 * a retry after a timeout or a restart mid-call never moves money twice.
 */
@Component
class Actions(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val policy: Policy,
    private val customRoles: CustomRoles,
    private val headers: ActorHeaders,
    private val gateway: GatewayClient,
    private val audit: AuditLog,
    private val clock: Clock,
    dashboardActions: List<DashboardAction>,
) {
    /** The actions the dashboard runs itself, by name (ADR-0031, ADR-0045). */
    private val own: Map<String, DashboardAction> = dashboardActions.flatMap { a -> a.names.map { it to a } }.toMap()

    private val log = LoggerFactory.getLogger(Actions::class.java)

    fun propose(s: Session, idempotencyKey: String, req: ProposeRequest): ActionView {
        val params = Catalog.prepared(s.tenant, req.action, req.params.orEmpty())
        // Refuses a malformed request now; the dashboard's own actions are checked by their executor.
        val mine = own[req.action]
        if (mine != null) {
            mine.check(s, req.action, req.target, params, req.reason)
        } else {
            Catalog.build(req.action, req.target, params, req.reason)
        }
        val id = "act_" + sha256("${s.tenant}\u0000${s.userId}\u0000$idempotencyKey").take(24)
        val paramsJson = JSONObjectUtils.toJSONString(params)
        find(s.tenant, id)?.let { existing ->
            if (existing.action != req.action ||
                existing.target != req.target ||
                existing.reason != req.reason ||
                JSONObjectUtils.toJSONString(existing.params) != paramsJson
            ) {
                throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
            }
            return existing
        }
        val d = policy.act(customRoles.user(s), req.action, req.target.takeIf { req.action in Catalog.userActions })
        if (!d.allow) {
            audit.append(s.tenant, s.userId, s.roles, "action.denied", "${req.action}:${req.target}", d.reason ?: "NOT_PERMITTED")
            throw ApiProblem(HttpStatus.FORBIDDEN, d.reason ?: "NOT_PERMITTED", "your roles do not allow this action")
        }
        val now = clock.instant()
        val makerRole = d.role ?: s.roles.first()
        val status = if (d.needsChecker) "PENDING" else "EXECUTING"
        tx.executeWithoutResult {
            jdbc
                .sql(
                    """
                    INSERT INTO actions (id, tenant_id, action, target, params, reason, maker_id, maker_role, maker_base, checkers, moves_money,
                                         status, expires_at, created_at, updated_at)
                    VALUES (:id, :t, :a, :target, :params, :reason, :maker, :role, :base, :checkers, :money, :status, :exp, :now, :now)
                    ON CONFLICT (id) DO NOTHING
                    """.trimIndent(),
                ).param("id", id)
                .param("t", s.tenant)
                .param("a", req.action)
                .param("target", req.target)
                .param("params", paramsJson)
                .param("reason", req.reason)
                .param("maker", s.userId)
                .param("role", makerRole)
                .param("base", customRoles.baseOf(s.tenant, makerRole))
                .param("checkers", d.checkers.joinToString(","))
                .param("money", d.movesMoney)
                .param("status", status)
                .param("exp", if (d.needsChecker) Timestamp.from(now.plusSeconds(d.expiresMinutes * 60)) else null)
                .param("now", Timestamp.from(now))
                .update()
            // What the dashboard changes itself is audited with both values when it is done.
            val change = if (mine == null) Change(null, Catalog.audited(params)) else null
            audit.append(s.tenant, s.userId, s.roles, "action.proposed", "${req.action}:$id", status, change = change)
        }
        if (status == "EXECUTING") run(id, 0)
        return find(s.tenant, id)!!
    }

    fun approve(s: Session, id: String): ActionView {
        val current = find(s.tenant, id) ?: throw notFound()
        // A repeated approval by the same checker answers with the action as it stands.
        if (current.checkerId == s.userId && current.status in setOf("EXECUTING", "DONE", "FAILED")) return current
        if (current.status != "PENDING") throw ApiProblem(HttpStatus.CONFLICT, "ACTION_NOT_PENDING", "the action is ${current.status}")
        if (expireIfDue(current)) throw ApiProblem(HttpStatus.CONFLICT, "ACTION_EXPIRED", "the action expired before approval")
        val d = policy.approve(
            customRoles.user(s),
            current.action,
            current.makerId,
            current.target.takeIf {
                current.action in
                    Catalog.userActions
            },
        )
        if (!d.allow) {
            audit.append(s.tenant, s.userId, s.roles, "action.approve.denied", "${current.action}:$id", d.reason ?: "NOT_PERMITTED")
            throw ApiProblem(HttpStatus.FORBIDDEN, d.reason ?: "NOT_PERMITTED", "you may not approve this action")
        }
        val checkerRole = d.role ?: s.roles.first()
        val moved =
            tx.execute {
                val n =
                    jdbc
                        .sql(
                            """
                            UPDATE actions SET status = 'EXECUTING', checker_id = :c, checker_role = :role, checker_base = :base,
                                   decided_at = :now, updated_at = :now
                            WHERE id = :id AND tenant_id = :t AND status = 'PENDING'
                            """.trimIndent(),
                        ).param("c", s.userId)
                        .param("role", checkerRole)
                        .param("base", customRoles.baseOf(s.tenant, checkerRole))
                        .param("now", Timestamp.from(clock.instant()))
                        .param("id", id)
                        .param("t", s.tenant)
                        .update()
                if (n == 1) audit.append(s.tenant, s.userId, s.roles, "action.approved", "${current.action}:$id", "APPROVED")
                n == 1
            }!!
        if (!moved) throw ApiProblem(HttpStatus.CONFLICT, "ACTION_NOT_PENDING", "another checker decided first")
        run(id, 0)
        return find(s.tenant, id)!!
    }

    /** A checker turns the action down (REJECTED) or sends it back to the maker (RETURNED). */
    fun decide(s: Session, id: String, verdict: String, note: String): ActionView {
        require(verdict == "REJECTED" || verdict == "RETURNED")
        if (note.isBlank() ||
            note.length > 500
        ) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "NOTE_REQUIRED", "give a note of up to 500 characters")
        }
        val current = find(s.tenant, id) ?: throw notFound()
        if (current.status == verdict && current.checkerId == s.userId) return current
        if (current.status != "PENDING") throw ApiProblem(HttpStatus.CONFLICT, "ACTION_NOT_PENDING", "the action is ${current.status}")
        if (expireIfDue(current)) throw ApiProblem(HttpStatus.CONFLICT, "ACTION_EXPIRED", "the action expired")
        val d = policy.approve(customRoles.user(s), current.action, current.makerId)
        if (!d.allow) throw ApiProblem(HttpStatus.FORBIDDEN, d.reason ?: "NOT_PERMITTED", "you may not decide this action")
        transition(s, current, verdict, note, d.role)
        return find(s.tenant, id)!!
    }

    /** The maker withdraws their own pending action. */
    fun cancel(s: Session, id: String): ActionView {
        val current = find(s.tenant, id) ?: throw notFound()
        if (current.makerId != s.userId) throw ApiProblem(HttpStatus.FORBIDDEN, "NOT_THE_MAKER", "only the maker can cancel")
        if (current.status == "CANCELLED") return current
        if (current.status != "PENDING") throw ApiProblem(HttpStatus.CONFLICT, "ACTION_NOT_PENDING", "the action is ${current.status}")
        transition(s, current, "CANCELLED", null, null)
        return find(s.tenant, id)!!
    }

    /** At most [BULK_LIMIT] at once; each action is approved, or refused, on its own. */
    fun bulkApprove(s: Session, ids: List<String>): List<BulkResult> {
        if (ids.isEmpty() || ids.size > BULK_LIMIT) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "BULK_LIMIT", "approve 1 to $BULK_LIMIT actions at once")
        }
        // One type per batch (ADR-0026), so a checker approves like with like.
        val types = ids.distinct().mapNotNull { find(s.tenant, it)?.action }.toSet()
        if (types.size > 1) throw ApiProblem(HttpStatus.BAD_REQUEST, "BULK_MIXED_TYPES", "approve one type of action at a time")
        return ids.distinct().map { id ->
            try {
                BulkResult(id, approve(s, id).status, null)
            } catch (e: ApiProblem) {
                BulkResult(id, null, e.code)
            }
        }
    }

    fun get(s: Session, id: String): ActionView = find(s.tenant, id) ?: throw notFound()

    fun list(s: Session, status: String?, limit: Int = 100): List<ActionView> {
        val user = customRoles.user(s)
        val decided = HashMap<Pair<String, String>, Boolean>()
        return jdbc.sql("$SELECT WHERE tenant_id = :t AND (CAST(:st AS VARCHAR) IS NULL OR status = :st) ORDER BY created_at DESC LIMIT :n")
            .param("t", s.tenant)
            .param("st", status)
            .param("n", limit.coerceIn(1, 500))
            .query { rs, _ -> view(rs) }
            .list()
            .map { a ->
                if (a.status != "PENDING") return@map a
                // The policy decides, once per action and maker; never your own (BR-09).
                val may = a.makerId != s.userId &&
                    decided.getOrPut(a.action to a.makerId) { policy.approve(user, a.action, a.makerId).allow }
                a.copy(mayDecide = may)
            }
    }

    @Scheduled(fixedDelayString = "\${dashboard-bff.actions.sweep:PT30S}")
    fun sweep() {
        expireDue()
        resumeStuck()
    }

    fun expireDue() {
        val now = clock.instant()
        jdbc.sql("$SELECT WHERE status = 'PENDING' AND expires_at <= :now")
            .param("now", Timestamp.from(now))
            .query { rs, _ -> view(rs) to rs.getString("tenant_id") }
            .list()
            .forEach { (a, tenant) -> expire(tenant, a) }
    }

    /** Actions left EXECUTING by a gateway timeout or a restart are sent again, same key. */
    fun resumeStuck() {
        val cutoff = clock.instant().minusSeconds(30)
        jdbc.sql("SELECT id, attempts FROM actions WHERE status = 'EXECUTING' AND updated_at < :cutoff")
            .param("cutoff", Timestamp.from(cutoff))
            .query { rs, _ -> rs.getString(1) to rs.getInt(2) }
            .list()
            .forEach { (id, attempts) -> run(id, attempts) }
    }

    /** Sends an EXECUTING action to the gateway. [attempts] guards against two runners at once. */
    private fun run(id: String, attempts: Int) {
        val now = clock.instant()
        val claimed =
            jdbc.sql(
                "UPDATE actions SET attempts = attempts + 1, updated_at = :now WHERE id = :id AND status = 'EXECUTING' AND attempts = :a",
            )
                .param("now", Timestamp.from(now))
                .param("id", id)
                .param("a", attempts)
                .update()
        if (claimed != 1) return
        val (a, tenant) =
            jdbc.sql("$SELECT WHERE id = :id").param("id", id).query { rs, _ -> view(rs) to rs.getString("tenant_id") }.single()
        val result =
            own[a.action]?.execute(tenant, a.action, id, a.target, a.params) ?: if (a.action in Catalog.notThroughGateway) {
                GatewayResult(501, "OPERATION_NOT_AVAILABLE")
            } else {
                send(a, id)
            }
        val final =
            when {
                result.succeeded -> "DONE"
                result.retryable && attempts + 1 < MAX_ATTEMPTS -> null
                else -> "FAILED"
            }
        record(tenant, a, id, final, result)
    }

    /** Signs the actor (and checker) headers and sends the action to gateway-v1. */
    private fun send(a: ActionView, id: String): GatewayResult {
        val call = Catalog.build(a.action, a.target, a.params, a.reason)
        return try {
            val actor = headers.actor(a.makerId, a.makerRole, a.makerBase, call.operationId)
            val checker = a.checkerId?.let {
                headers.checker(
                    it,
                    a.checkerRole!!,
                    a.checkerBase ?: a.checkerRole,
                    call.operationId,
                    id,
                    call.body ?: ByteArray(0),
                )
            }
            gateway.send(call, id, actor, checker)
        } catch (e: example.facepal.crypto.VaultUnavailable) {
            log.warn("signing unavailable for an action; will retry")
            GatewayResult(null, "SIGNING_UNAVAILABLE")
        }
    }

    private fun record(tenant: String, a: ActionView, id: String, final: String?, result: GatewayResult) {
        tx.executeWithoutResult {
            jdbc.sql(
                "UPDATE actions SET status = COALESCE(:st, status), result_status = :rs, result_code = :rc, updated_at = :now WHERE id = :id",
            )
                .param("st", final)
                .param("rs", result.status)
                .param("rc", result.code)
                .param("now", Timestamp.from(clock.instant()))
                .param("id", id)
                .update()
            if (final != null) {
                audit.append(
                    tenant,
                    "system",
                    emptyList(),
                    "action.executed",
                    "${a.action}:$id",
                    if (final ==
                        "DONE"
                    ) {
                        "DONE"
                    } else {
                        "FAILED:${result.code}"
                    },
                )
            }
        }
    }

    private fun expireIfDue(a: ActionView): Boolean {
        if (a.expiresAt == null || clock.instant().isBefore(a.expiresAt)) return false
        val tenant = jdbc.sql("SELECT tenant_id FROM actions WHERE id = :id").param("id", a.id).query(String::class.java).single()
        expire(tenant, a)
        return true
    }

    private fun expire(tenant: String, a: ActionView) {
        tx.executeWithoutResult {
            val n =
                jdbc.sql("UPDATE actions SET status = 'EXPIRED', updated_at = :now WHERE id = :id AND status = 'PENDING'")
                    .param("now", Timestamp.from(clock.instant()))
                    .param("id", a.id)
                    .update()
            if (n == 1) audit.append(tenant, "system", emptyList(), "action.expired", "${a.action}:${a.id}", "EXPIRED")
        }
    }

    private fun transition(s: Session, a: ActionView, status: String, note: String?, role: String?) {
        tx.executeWithoutResult {
            val checker = status != "CANCELLED"
            val n =
                jdbc
                    .sql(
                        """
                        UPDATE actions SET status = :st, decision_note = :note, decided_at = :now, updated_at = :now,
                               checker_id = CASE WHEN :checker THEN :u ELSE checker_id END,
                               checker_role = CASE WHEN :checker THEN :role ELSE checker_role END
                        WHERE id = :id AND tenant_id = :t AND status = 'PENDING'
                        """.trimIndent(),
                    ).param("st", status)
                    .param("note", note)
                    .param("now", Timestamp.from(clock.instant()))
                    .param("checker", checker)
                    .param("u", s.userId)
                    .param("role", role)
                    .param("id", a.id)
                    .param("t", s.tenant)
                    .update()
            if (n != 1) throw ApiProblem(HttpStatus.CONFLICT, "ACTION_NOT_PENDING", "another user decided first")
            audit.append(s.tenant, s.userId, s.roles, "action.${status.lowercase()}", "${a.action}:${a.id}", status)
        }
    }

    private fun find(tenant: String, id: String): ActionView? =
        jdbc.sql("$SELECT WHERE id = :id AND tenant_id = :t").param("id", id).param("t", tenant).query { rs, _ ->
            view(rs)
        }.optional().orElse(null)

    private fun notFound() = ApiProblem(HttpStatus.NOT_FOUND, "ACTION_NOT_FOUND", "no such action")

    private fun view(rs: ResultSet) = ActionView(
        id = rs.getString("id"),
        action = rs.getString("action"),
        target = rs.getString("target"),
        params = JSONObjectUtils.parse(rs.getString("params")),
        reason = rs.getString("reason"),
        makerId = rs.getString("maker_id"),
        makerRole = rs.getString("maker_role"),
        makerBase = rs.getString("maker_base") ?: rs.getString("maker_role"),
        status = rs.getString("status"),
        checkers = rs.getString("checkers").split(',').filter { it.isNotBlank() },
        movesMoney = rs.getBoolean("moves_money"),
        expiresAt = rs.getTimestamp("expires_at")?.toInstant(),
        checkerId = rs.getString("checker_id"),
        checkerRole = rs.getString("checker_role"),
        checkerBase = rs.getString("checker_base"),
        decisionNote = rs.getString("decision_note"),
        resultStatus = rs.getObject("result_status") as Int?,
        resultCode = rs.getString("result_code"),
        createdAt = rs.getTimestamp("created_at").toInstant(),
    )

    companion object {
        const val BULK_LIMIT = 50
        const val MAX_ATTEMPTS = 10
        private const val SELECT = "SELECT * FROM actions"
    }
}
