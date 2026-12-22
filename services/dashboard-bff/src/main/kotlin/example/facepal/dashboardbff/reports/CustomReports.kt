package example.facepal.dashboardbff.reports

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import example.facepal.dashboardbff.audit.AuditLog
import example.facepal.dashboardbff.audit.Change
import example.facepal.dashboardbff.auth.OidcClient.Companion.sha256
import example.facepal.dashboardbff.auth.Session
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock

data class CustomRequest(
    val name: String,
    val reportId: String,
    val columns: List<String> = emptyList(),
    val filters: List<Filter> = emptyList(),
    val groupBy: List<String> = emptyList(),
    val sums: List<String> = emptyList(),
)

data class CustomReport(val id: String, val name: String, val reportId: String, val shape: Shape, val createdAt: String)

/** The report builder's saved reports (RP-F6, ADR-0073): each user's own, at most [MAX], seen by nobody else. */
@Component
class CustomReports(
    private val jdbc: JdbcClient,
    private val audit: AuditLog,
    private val mapper: ObjectMapper,
    private val clock: Clock,
) {
    fun list(s: Session): List<CustomReport> =
        jdbc.sql("$SELECT WHERE tenant_id = :t AND owner_id = :u AND deleted_at IS NULL ORDER BY created_at DESC, id")
            .param("t", s.tenant).param("u", s.userId).query { rs, _ -> row(rs) }.list()

    /** The user's own report [id], unless it was deleted. */
    fun find(tenant: String, userId: String, id: String): CustomReport =
        jdbc.sql("$SELECT WHERE tenant_id = :t AND owner_id = :u AND id = :id AND deleted_at IS NULL")
            .param("t", tenant).param("u", userId).param("id", id).query { rs, _ -> row(rs) }.optional()
            .orElseThrow { ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such custom report") }

    /** [def] is the base report, which the caller has already checked the user may run. */
    fun create(s: Session, idempotencyKey: String, def: ReportDef, req: CustomRequest): CustomReport {
        if (!NAME.matches(req.name) || req.name.isBlank()) bad("a name is 1 to 60 letters, digits, spaces and plain punctuation")
        val shape = Shape(req.columns, req.filters, req.groupBy, req.sums)
        shape.check(def)
        val id = "rpc_" + sha256("${s.tenant}\u0000${s.userId}\u0000$idempotencyKey").take(24)
        val json = mapper.writeValueAsString(shape)
        if (list(s).none { it.id == id }) {
            if (list(s).size >= MAX) throw ApiProblem(HttpStatus.CONFLICT, "TOO_MANY_REPORTS", "at most $MAX; delete one first")
            val added =
                jdbc.sql(
                    """
                    INSERT INTO custom_reports (tenant_id, id, owner_id, report_id, name, definition, created_at)
                    VALUES (:t, :id, :u, :r, :n, :d, :now) ON CONFLICT (tenant_id, id) DO NOTHING
                    """.trimIndent(),
                ).param("t", s.tenant).param("id", id).param("u", s.userId).param("r", def.id).param("n", req.name).param("d", json)
                    .param("now", Timestamp.from(clock.instant())).update()
            if (added == 1) {
                val what = mapOf("columns" to shape.columns, "group_by" to shape.groupBy, "sums" to shape.sums)
                audit.append(s.tenant, s.userId, s.roles, "report.custom.saved", "${def.id}:$id", "OK", change = Change(null, what))
            }
        }
        val saved = find(s.tenant, s.userId, id)
        if (saved.reportId != def.id || saved.name != req.name || saved.shape != shape) {
            throw ApiProblem(HttpStatus.CONFLICT, "IDEMPOTENCY_CONFLICT", "Idempotency-Key reused with a different request")
        }
        return saved
    }

    fun delete(s: Session, id: String) {
        val report = find(s.tenant, s.userId, id)
        jdbc.sql("UPDATE custom_reports SET deleted_at = :now WHERE tenant_id = :t AND id = :id AND deleted_at IS NULL")
            .param("now", Timestamp.from(clock.instant())).param("t", s.tenant).param("id", id).update()
        audit.append(s.tenant, s.userId, s.roles, "report.custom.deleted", "${report.reportId}:$id", "OK")
    }

    private fun row(rs: ResultSet) = CustomReport(
        rs.getString("id"),
        rs.getString("name"),
        rs.getString("report_id"),
        mapper.readValue(rs.getString("definition")),
        rs.getTimestamp("created_at").toInstant().toString(),
    )

    private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

    companion object {
        const val MAX = 50
        private val NAME = Regex("^[\\p{L}\\p{M}\\p{N} .,()&'/_%-]{1,60}$")
        private const val SELECT = "SELECT id, name, report_id, definition, created_at FROM custom_reports"
    }
}
