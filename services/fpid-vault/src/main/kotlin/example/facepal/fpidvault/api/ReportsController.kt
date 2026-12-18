package example.facepal.fpidvault.api

import example.facepal.kit.ApiProblem
import example.facepal.kit.ReportPeriod
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.Timestamp
import java.time.Clock

/**
 * gateway-v1 `getReportData` for RP-12 enrolment and re-enrolment (ADR-0050), reached only
 * through gateway-api. Counts per week (weeks start on Monday in the report's time zone); never
 * an FPID, a device, a reference or anything about a face. The vault keeps only the latest
 * re-enrolment request of an FPID, so an earlier request asked again is counted once, in the
 * week of the latest.
 */
@RestController
@RequestMapping("/internal/gateway/v1/reports")
class ReportsController(private val jdbc: JdbcClient, private val clock: Clock) {
    @GetMapping("/{reportId}")
    fun report(
        @RequestHeader(CustomerController.TENANT) tenant: String,
        @PathVariable reportId: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(name = "time_zone", required = false, defaultValue = "Asia/Hebron") timeZone: String,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
    ): Map<String, Any?> {
        if (reportId != "RP-12") throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such report")
        val p = ReportPeriod.parse(from, to, timeZone)
        ReportPeriod.noMerchant(merchantId)
        return mapOf(
            "report_id" to reportId,
            "from" to p.from.toString(),
            "to" to p.to.toString(),
            "time_zone" to p.zone.id,
            "generated_at" to clock.instant().toString(),
            "columns" to COLUMNS,
            "rows" to enrolments(tenant, p),
        )
    }

    /**
     * New FPIDs and their iDplus link; devices added to an FPID that already had one (a second
     * phone, or enrolling again); re-enrolments requested; and the devices enrolled after their
     * FPID's request, which answer it.
     */
    private fun enrolments(tenant: String, p: ReportPeriod): List<List<String?>> = jdbc
        .sql(
            """
            WITH ev AS (
                SELECT date_trunc('week', created_at AT TIME ZONE :zone) AS wk, 1 AS nf,
                       CASE WHEN idplus_verified_at IS NULL THEN 0 ELSE 1 END AS li, 0 AS da, 0 AS rr, 0 AS rd
                FROM fpids
                WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end
                UNION ALL
                SELECT date_trunc('week', d.created_at AT TIME ZONE :zone), 0, 0, 1, 0,
                       CASE WHEN f.reenrolment_requested_at IS NOT NULL AND d.created_at > f.reenrolment_requested_at THEN 1 ELSE 0 END
                FROM devices d JOIN fpids f ON f.id = d.fpid
                WHERE d.tenant_id = :tenant AND d.created_at >= :start AND d.created_at < :end
                  AND EXISTS (SELECT 1 FROM devices e WHERE e.fpid = d.fpid
                              AND (e.created_at < d.created_at OR (e.created_at = d.created_at AND e.id < d.id)))
                UNION ALL
                SELECT date_trunc('week', reenrolment_requested_at AT TIME ZONE :zone), 0, 0, 0, 1, 0
                FROM fpids
                WHERE tenant_id = :tenant AND reenrolment_requested_at >= :start AND reenrolment_requested_at < :end
            )
            SELECT to_char(wk, 'YYYY-MM-DD') AS week, sum(nf) AS nf, sum(li) AS li, sum(da) AS da, sum(rr) AS rr, sum(rd) AS rd
            FROM ev GROUP BY wk ORDER BY wk
            """.trimIndent(),
        ).param("tenant", tenant)
        .param("zone", p.zone.id)
        .param("start", Timestamp.from(p.start))
        .param("end", Timestamp.from(p.end))
        .query { rs, _ ->
            val nf = rs.getLong("nf")
            val li = rs.getLong("li")
            listOf(
                rs.getString("week"),
                nf.toString(),
                li.toString(),
                (nf - li).toString(),
                rs.getLong("da").toString(),
                rs.getLong("rr").toString(),
                rs.getLong("rd").toString(),
            )
        }.list()

    companion object {
        val COLUMNS =
            listOf(
                "week_starting",
                "new_fpids",
                "idplus_linked",
                "idplus_not_linked",
                "devices_added",
                "reenrolments_requested",
                "devices_reenrolled",
            )
    }
}
