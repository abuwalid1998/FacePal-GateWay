package example.facepal.paymentrequest.settings

import com.fasterxml.jackson.databind.ObjectMapper
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant

/** The rollout in force from the dashboard (ADR-0060): applied over the tenant file's values. */
data class Rollout(val version: Int, val rolloutPercent: Int, val cohorts: List<String>, val killSwitch: Boolean, val changedAt: Instant)

/** One approved change as the history shows it (IN-05, ADR-0061). */
data class RolloutVersion(
    val version: Int,
    val rolloutPercent: Int,
    val cohorts: List<String>,
    val killSwitch: Boolean,
    val changedAt: Instant,
    val changedBy: String,
    val approvedBy: String,
)

/** A rollout change as the dashboard asked for it, checked against the settings in force. */
data class RolloutChange(val fromVersion: Int, val rolloutPercent: Int, val cohorts: List<String>, val killSwitch: Boolean)

/**
 * Rollout changes approved on the bank's dashboard (gateway-v1 putSdkSettings, IN-04, ADR-0060).
 * An engineer makes the change and a fraud manager approves it (the dashboard's policy);
 * gateway-api verified both and forwards them. Only the share, the cohorts and the bank's kill
 * switch change here: thresholds, fallback and minimum version stay in the reviewed tenant file.
 */
class RolloutChanges(
    private val jdbc: JdbcClient,
    private val idempotency: IdempotentResponses,
    private val clock: Clock,
    private val mapper: ObjectMapper = ObjectMapper(),
) {
    private val log = LoggerFactory.getLogger(RolloutChanges::class.java)

    /** The change in force for [tenantId], or null while the tenant file alone sets the rollout. */
    fun current(tenantId: String): Rollout? = jdbc
        .sql(
            """
            SELECT version, rollout_percent, cohorts, kill_switch, changed_at FROM sdk_rollout_changes
            WHERE tenant_id = :t ORDER BY version DESC LIMIT 1
            """.trimIndent(),
        ).param("t", tenantId)
        .query { rs, _ ->
            Rollout(
                rs.getInt(1),
                rs.getInt(2),
                mapper.readValue(rs.getString(3), Array<String>::class.java).toList(),
                rs.getBoolean(4),
                rs.getTimestamp(5).toInstant(),
            )
        }.optional()
        .orElse(null)

    /** Up to [limit] changes of [tenantId] below version [before], newest first (IN-05, ADR-0061). */
    fun history(tenantId: String, before: Int, limit: Int): List<RolloutVersion> = jdbc
        .sql(
            """
            SELECT version, rollout_percent, cohorts, kill_switch, changed_at, changed_by, approved_by
            FROM sdk_rollout_changes WHERE tenant_id = :t AND version < :before ORDER BY version DESC LIMIT :n
            """.trimIndent(),
        ).param("t", tenantId)
        .param("before", before)
        .param("n", limit)
        .query { rs, _ ->
            RolloutVersion(
                rs.getInt(1),
                rs.getInt(2),
                mapper.readValue(rs.getString(3), Array<String>::class.java).toList(),
                rs.getBoolean(4),
                rs.getTimestamp(5).toInstant(),
                rs.getString(6),
                rs.getString(7),
            )
        }.list()

    /**
     * Records [change] by [maker], approved by [checker], once per Idempotency-Key. A change made
     * from a version that is no longer in force is refused (409 VERSION_CHANGED), so an approval
     * given late cannot undo a newer change. [render] answers with the settings now in force.
     */
    fun apply(
        tenantId: String,
        change: RolloutChange,
        maker: String,
        checker: String?,
        key: String,
        fingerprint: String,
        render: () -> Map<String, Any?>,
    ): StoredResponse {
        if (checker == null) throw ApiProblem(HttpStatus.FORBIDDEN, "CHECKER_REQUIRED", "a rollout change needs a checker")
        if (checker == maker) throw ApiProblem(HttpStatus.FORBIDDEN, "MAKER_CANNOT_APPROVE", "the checker must be someone else")
        return idempotency.execute("sdk-rollout", key, tenantId, fingerprint) {
            val inForce = current(tenantId)?.version ?: 0
            if (inForce != change.fromVersion) throw versionChanged()
            val inserted =
                jdbc
                    .sql(
                        """
                        INSERT INTO sdk_rollout_changes
                            (tenant_id, version, rollout_percent, cohorts, kill_switch, changed_by, approved_by, changed_at)
                        VALUES (:t, :v, :p, :c, :k, :by, :checker, :now)
                        ON CONFLICT (tenant_id, version) DO NOTHING
                        """.trimIndent(),
                    ).param("t", tenantId)
                    .param("v", inForce + 1)
                    .param("p", change.rolloutPercent)
                    .param("c", mapper.writeValueAsString(change.cohorts))
                    .param("k", change.killSwitch)
                    .param("by", maker)
                    .param("checker", checker)
                    .param("now", Timestamp.from(clock.instant()))
                    .update()
            if (inserted == 0) throw versionChanged()
            log.info("sdk rollout changed tenant={} version={} rollout_percent={}", tenantId, inForce + 1, change.rolloutPercent)
            StoredResponse(200, mapper.writeValueAsString(render()))
        }
    }

    private fun versionChanged() = ApiProblem(HttpStatus.CONFLICT, "VERSION_CHANGED", "the rollout changed since this change was made")
}
