package example.facepal.transactionengine.integrations

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.data.IdempotentResponses
import example.facepal.data.StoredResponse
import example.facepal.kit.ApiProblem
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** The limits the monitor works with for one bank (ADR-0077); FacePal's own until the bank sets others. */
data class MonitorLimits(val answerExpectedSeconds: Long = 10, val slowAfterSeconds: Long = 10, val unknownLimit: Int = 3)

/**
 * A bank's connection settings, version by version (IN-04 to IN-06, ADR-0077). One engineer
 * proposes, another approves (the dashboard's policy; gateway-api verified both). FacePal never
 * resolves a reference, so a wrong one cannot make it call anything.
 */
class IntegrationSettings(
    private val jdbc: JdbcClient,
    private val idempotency: IdempotentResponses,
    private val clock: Clock,
    private val probe: HealthProbe,
    private val mapper: ObjectMapper,
) {
    private val log = LoggerFactory.getLogger(IntegrationSettings::class.java)

    private data class Version(
        val version: Int,
        val settings: Map<String, String>,
        val changedAt: Instant,
        val changedBy: String,
        val approvedBy: String,
    ) {
        fun view(): Map<String, Any?> = linkedMapOf(
            "version" to version,
            "settings" to settings,
            "changed_at" to changedAt.toString(),
            "changed_by" to changedBy,
            "approved_by" to approvedBy,
        )
    }

    private fun known(service: String): List<Field> = IntegrationFields.services[service]
        ?: throw ApiProblem(HttpStatus.NOT_FOUND, "UNKNOWN_SERVICE", "no settings are kept for this service")

    private fun version(rs: ResultSet) =
        Version(rs.getInt(1), mapper.readValue(rs.getString(2)), rs.getTimestamp(3).toInstant(), rs.getString(4), rs.getString(5))

    private fun current(tenant: String, service: String): Version? = versions(tenant, service, Int.MAX_VALUE, 1).firstOrNull()

    private fun versions(tenant: String, service: String, before: Int, limit: Int): List<Version> = jdbc
        .sql(
            """
            SELECT version, settings, changed_at, changed_by, approved_by FROM integration_settings
            WHERE tenant_id = :t AND service = :s AND version < :before ORDER BY version DESC LIMIT :n
            """.trimIndent(),
        ).param("t", tenant)
        .param("s", service)
        .param("before", before)
        .param("n", limit)
        .query { rs, _ -> version(rs) }
        .list()

    /** gateway-v1 `getIntegrationSettings`: what is in force, and the fields a form may offer. Version 0: nothing set yet. */
    fun read(tenant: String, service: String): Map<String, Any?> {
        val fields = known(service)
        val now = current(tenant, service)
        return mapOf("service" to service) + (now?.view() ?: mapOf("version" to 0, "settings" to emptyMap<String, String>())) +
            mapOf("fields" to fields.map { it.view() }, "testable" to IntegrationFields.testable(service))
    }

    /** gateway-v1 `listIntegrationSettingsHistory` (IN-05), newest first. */
    fun history(tenant: String, service: String, limit: Int, cursor: String?): Map<String, Any?> {
        known(service)
        if (limit !in 1..100) throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "limit is 1 to 100")
        val before = when {
            cursor == null -> Int.MAX_VALUE
            else -> cursor.toIntOrNull()?.takeIf { it > 0 } ?: throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", "unknown cursor")
        }
        val found = versions(tenant, service, before, limit + 1)
        val page = found.take(limit)
        return mapOf("items" to page.map { it.view() }, "next_cursor" to if (found.size > limit) page.last().version.toString() else null)
    }

    /**
     * gateway-v1 `putIntegrationSettings`: the whole set of values, made from version [from]. A
     * change approved after a newer one is refused, so it cannot undo what nobody saw (409).
     */
    fun put(
        tenant: String,
        service: String,
        from: Int,
        settings: Map<String, String>,
        maker: String,
        checker: String,
        key: String,
        fingerprint: String,
    ): StoredResponse {
        known(service)
        val problems = IntegrationFields.problems(service, settings)
        if (problems.isNotEmpty()) {
            throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_SETTINGS", problems.entries.joinToString("; ") { "${it.key} ${it.value}" })
        }
        return idempotency.execute("integration-settings", key, tenant, fingerprint) {
            val inForce = current(tenant, service)?.version ?: 0
            val stored = if (inForce != from) {
                0
            } else {
                jdbc
                    .sql(
                        """
                        INSERT INTO integration_settings (tenant_id, service, version, settings, changed_by, approved_by, changed_at)
                        VALUES (:t, :s, :v, :settings, :by, :checker, :now) ON CONFLICT (tenant_id, service, version) DO NOTHING
                        """.trimIndent(),
                    ).param("t", tenant)
                    .param("s", service)
                    .param("v", inForce + 1)
                    .param("settings", mapper.writeValueAsString(settings.toSortedMap()))
                    .param("by", maker)
                    .param("checker", checker)
                    .param("now", Timestamp.from(clock.instant()))
                    .update()
            }
            if (stored == 0) {
                throw ApiProblem(HttpStatus.CONFLICT, "VERSION_CHANGED", "the settings changed since this change was made")
            }
            log.info("integration settings changed tenant={} service={} version={}", tenant, service, inForce + 1)
            StoredResponse(200, mapper.writeValueAsString(read(tenant, service)))
        }
    }

    /**
     * gateway-v1 `checkIntegrationConnection` (IN-04): one heartbeat to the bank's connector now.
     * It changes nothing and is not counted by the monitor.
     */
    fun check(tenant: String, service: String): Map<String, Any?> {
        known(service)
        if (!IntegrationFields.testable(service)) {
            throw ApiProblem(HttpStatus.CONFLICT, "NOT_TESTABLE", "FacePal has no connection of its own to this service")
        }
        if (tenant !in probe.tenants()) {
            throw ApiProblem(HttpStatus.CONFLICT, "NOT_TESTABLE", "no connector is set up for this bank")
        }
        val p = probe.check(tenant)
        return linkedMapOf<String, Any?>(
            "service" to service,
            "checked" to "connector",
            "ok" to p.ok,
            "latency_ms" to p.latencyMs,
            "checked_at" to clock.instant().toString(),
            "certificate_expires_at" to p.certificateExpiresAt?.toString(),
        ).filterValues { it != null }
    }

    fun limits(tenant: String): MonitorLimits {
        val s = current(tenant, "iburaq")?.settings ?: return MonitorLimits()
        val d = MonitorLimits()
        return MonitorLimits(
            s["answer_expected_seconds"]?.toLongOrNull() ?: d.answerExpectedSeconds,
            s["slow_after_seconds"]?.toLongOrNull() ?: d.slowAfterSeconds,
            s["unknown_limit"]?.toIntOrNull() ?: d.unknownLimit,
        )
    }

    /**
     * IN-07: when each key or certificate the bank wrote down expires, for the dashboard's
     * warnings. Its name and date only; the reference stays with the settings.
     */
    fun expiries(tenant: String): List<Map<String, Any?>> {
        val s = current(tenant, "gateway")?.settings ?: return emptyList()
        return IntegrationFields.HELD.mapNotNull { name ->
            s["${name}_expires_on"]?.let {
                mapOf(
                    "service" to "gateway",
                    "name" to name,
                    "expires_at" to LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toString(),
                )
            }
        }
    }
}
