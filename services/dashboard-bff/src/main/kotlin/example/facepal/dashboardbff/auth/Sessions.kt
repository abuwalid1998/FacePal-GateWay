package example.facepal.dashboardbff.auth

import example.facepal.dashboardbff.DashboardProperties
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.auth.OidcClient.Companion.randomToken
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

/** A signed-in dashboard user. [token] is only known while the request that created it runs. */
data class Session(
    val tenant: String,
    val userId: String,
    val displayName: String?,
    val roles: List<String>,
    val elevated: Boolean,
    val csrf: String,
    val expiresAt: Instant,
)

data class LoginStart(val state: String, val redirect: String)

data class NewSession(val token: String, val session: Session)

/**
 * Sign-in and sessions (AD-04, ADR-0026). The browser holds a random token in a `__Host-`
 * cookie; the table holds its SHA-256. A session ends after [DashboardProperties.Session.idle]
 * without a request or [DashboardProperties.Session.maximum] after sign-in, and a new sign-in
 * ends the user's other sessions (one session per user).
 */
@Component
class Sessions(
    private val jdbc: JdbcClient,
    private val tx: TransactionTemplate,
    private val oidc: OidcClient,
    private val audit: AuditLog,
    private val props: DashboardProperties,
    private val clock: Clock,
) {
    private val cfg get() = props.session

    fun startLogin(): LoginStart {
        val state = randomToken()
        val nonce = randomToken()
        val verifier = randomToken(48)
        jdbc
            .sql("INSERT INTO login_requests (state_hash, nonce, verifier, created_at) VALUES (:s, :n, :v, :at)")
            .param("s", sha256(state))
            .param("n", nonce)
            .param("v", verifier)
            .param("at", Timestamp.from(clock.instant()))
            .update()
        return LoginStart(state, oidc.authorizeUrl(state, nonce, verifier))
    }

    /** Finishes the code flow. The login request is used once, whatever the outcome. */
    fun finishLogin(state: String, code: String): NewSession {
        val now = clock.instant()
        val pending =
            tx.execute {
                val row =
                    jdbc
                        .sql("SELECT nonce, verifier, created_at FROM login_requests WHERE state_hash = :s FOR UPDATE")
                        .param("s", sha256(state))
                        .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getTimestamp(3).toInstant()) }
                        .optional()
                        .orElse(null)
                jdbc.sql("DELETE FROM login_requests WHERE state_hash = :s OR created_at < :old")
                    .param("s", sha256(state))
                    .param("old", Timestamp.from(now.minus(cfg.loginTimeout)))
                    .update()
                row
            } ?: throw ApiProblem(HttpStatus.UNAUTHORIZED, "LOGIN_EXPIRED", "start the sign-in again")
        if (pending.third.plus(
                cfg.loginTimeout,
            ).isBefore(now)
        ) {
            throw ApiProblem(HttpStatus.UNAUTHORIZED, "LOGIN_EXPIRED", "start the sign-in again")
        }
        val identity =
            try {
                oidc.signIn(code, pending.second, pending.first)
            } catch (e: ApiProblem) {
                audit.append(props.tenant, "unknown", emptyList(), "login", "dashboard", e.code)
                throw e
            }
        return open(identity)
    }

    private fun open(identity: Identity): NewSession {
        val now = clock.instant()
        val token = randomToken()
        val session =
            Session(
                tenant = props.tenant,
                userId = identity.userId,
                displayName = identity.displayName,
                roles = identity.roles,
                elevated = identity.elevated,
                csrf = randomToken(),
                expiresAt = now.plus(cfg.maximum),
            )
        tx.executeWithoutResult {
            val replaced =
                jdbc
                    .sql(
                        """
                        UPDATE sessions SET ended_at = :now, end_reason = 'REPLACED'
                        WHERE tenant_id = :t AND user_id = :u AND ended_at IS NULL
                        """.trimIndent(),
                    ).param("now", Timestamp.from(now))
                    .param("t", session.tenant)
                    .param("u", session.userId)
                    .update()
            jdbc
                .sql(
                    """
                    INSERT INTO sessions (id_hash, tenant_id, user_id, display_name, roles, elevated, csrf, created_at, last_seen_at, expires_at)
                    VALUES (:id, :t, :u, :name, :roles, :elev, :csrf, :now, :now, :exp)
                    """.trimIndent(),
                ).param("id", sha256(token))
                .param("t", session.tenant)
                .param("u", session.userId)
                .param("name", session.displayName)
                .param("roles", session.roles.joinToString(","))
                .param("elev", session.elevated)
                .param("csrf", session.csrf)
                .param("now", Timestamp.from(now))
                .param("exp", Timestamp.from(session.expiresAt))
                .update()
            if (replaced > 0) audit.append(session.tenant, session.userId, session.roles, "session.replaced", "dashboard", "ENDED")
            audit.append(session.tenant, session.userId, session.roles, "login", "dashboard", "OK")
        }
        return NewSession(token, session)
    }

    /** The live session for [token], with its idle clock restarted; null when there is none. */
    fun resolve(token: String?): Session? {
        if (token.isNullOrBlank() || token.length > 100) return null
        val now = clock.instant()
        return tx.execute {
            val row =
                jdbc
                    .sql(
                        """
                        SELECT tenant_id, user_id, display_name, roles, csrf, last_seen_at, expires_at, elevated
                        FROM sessions WHERE id_hash = :id AND ended_at IS NULL FOR UPDATE
                        """.trimIndent(),
                    ).param("id", sha256(token))
                    .query { rs, _ ->
                        Pair(
                            Session(
                                rs.getString(1),
                                rs.getString(2),
                                rs.getString(3),
                                rs.getString(4).split(',').filter { it.isNotBlank() },
                                rs.getBoolean(8),
                                rs.getString(5),
                                rs.getTimestamp(7).toInstant(),
                            ),
                            rs.getTimestamp(6).toInstant(),
                        )
                    }.optional()
                    .orElse(null) ?: return@execute null
            val (session, lastSeen) = row
            val reason =
                when {
                    !now.isBefore(session.expiresAt) -> "MAXIMUM"
                    !now.isBefore(lastSeen.plus(cfg.idle)) -> "IDLE"
                    else -> null
                }
            if (reason != null) {
                end(token, reason, now)
                audit.append(session.tenant, session.userId, session.roles, "session.timeout", "dashboard", reason)
                return@execute null
            }
            jdbc.sql("UPDATE sessions SET last_seen_at = :now WHERE id_hash = :id")
                .param("now", Timestamp.from(now))
                .param("id", sha256(token))
                .update()
            session
        }
    }

    fun logout(token: String, session: Session) {
        tx.executeWithoutResult {
            end(token, "LOGOUT", clock.instant())
            audit.append(session.tenant, session.userId, session.roles, "logout", "dashboard", "OK")
        }
    }

    private fun end(token: String, reason: String, now: Instant) {
        jdbc.sql("UPDATE sessions SET ended_at = :now, end_reason = :r WHERE id_hash = :id AND ended_at IS NULL")
            .param("now", Timestamp.from(now))
            .param("r", reason)
            .param("id", sha256(token))
            .update()
    }
}
