package example.facepal.riskengine.api

import example.facepal.kit.ApiProblem
import example.facepal.kit.ReportPeriod
import example.facepal.kit.ReportPeriod.Companion.rate
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.sql.Timestamp
import java.time.Clock

private typealias Table = Pair<List<String>, List<List<String?>>>

/**
 * gateway-v1 `getReportData` for the reports the risk engine holds the data for (ADR-0050):
 * aggregates worked out in SQL, every cell a string or null. Counts and scores only: never a
 * device ID, an FPID or anything about a face (FC-05). gateway-api routes these paths here.
 */
@Component
class RiskReports(private val jdbc: JdbcClient, private val clock: Clock) {
    fun run(tenant: String, reportId: String, from: String?, to: String?, timeZone: String, merchantId: String?): Map<String, Any?> {
        val p = ReportPeriod.parse(from, to, timeZone)
        ReportPeriod.merchant(merchantId)
        val (columns, rows) =
            when (reportId) {
                "RP-09" -> faceChecks(tenant, p, merchantId)
                "RP-10" -> faceFraud(tenant, p, merchantId)
                "RP-11" -> deviceHealth(tenant, p, merchantId)
                "RP-13" -> scoreDistributions(tenant, p, merchantId)
                else -> throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such report")
            }
        return mapOf(
            "report_id" to reportId,
            "from" to p.from.toString(),
            "to" to p.to.toString(),
            "time_zone" to p.zone.id,
            "generated_at" to clock.instant().toString(),
            "columns" to columns,
            "rows" to rows,
        )
    }

    /**
     * RP-09: face checks per day with their outcomes and rates, and the failures by the step that
     * refused them (FC-02). The failure rate counts blocked checks too: the customer did not pay.
     */
    private fun faceChecks(tenant: String, p: ReportPeriod, merchant: String?): Table {
        ReportPeriod.noMerchant(merchant)
        val rows =
            jdbc
                .sql(
                    """
                    SELECT to_char(created_at AT TIME ZONE :zone, 'YYYY-MM-DD') AS day, count(*) AS n,
                           count(*) FILTER (WHERE result = 'passed') AS passed,
                           count(*) FILTER (WHERE result = 'step_up') AS step_up,
                           count(*) FILTER (WHERE result = 'failed') AS failed,
                           count(*) FILTER (WHERE result = 'blocked') AS blocked,
                           ${STEPS.joinToString(",\n") { "count(*) FILTER (WHERE failed_step = '$it') AS step_$it" }}
                    FROM face_checks
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end
                    GROUP BY 1 ORDER BY 1
                    """.trimIndent(),
                ).params(params(tenant, p))
                .query { rs, _ ->
                    val n = rs.getLong("n")
                    val refused = rs.getLong("failed") + rs.getLong("blocked")
                    listOf(
                        rs.getString("day"),
                        n.toString(),
                        rs.getLong("passed").toString(),
                        rs.getLong("step_up").toString(),
                        rs.getLong("failed").toString(),
                        rs.getLong("blocked").toString(),
                        rate(rs.getLong("passed"), n),
                        rate(rs.getLong("step_up"), n),
                        rate(refused, n),
                    ) + STEPS.map { rs.getLong("step_$it").toString() }
                }.list()
        return listOf("date", "checks", "passed", "step_up", "failed", "blocked", "pass_rate", "step_up_rate", "fail_rate") +
            STEPS.map { "failed_$it" } to rows
    }

    /** RP-10: face fraud attempts (checks with an FF code) per day, FF type and device model. */
    private fun faceFraud(tenant: String, p: ReportPeriod, merchant: String?): Table {
        ReportPeriod.noMerchant(merchant)
        val rows =
            jdbc
                .sql(
                    """
                    SELECT to_char(created_at AT TIME ZONE :zone, 'YYYY-MM-DD') AS day, fraud_type, device_model, count(*) AS n
                    FROM face_checks
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end AND fraud_type IS NOT NULL
                    GROUP BY 1, 2, 3 ORDER BY day, fraud_type COLLATE "C", device_model COLLATE "C"
                    """.trimIndent(),
                ).params(params(tenant, p))
                .query { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4).toString()) }
                .list()
        return listOf("date", "fraud_type", "device_model", "attempts") to rows
    }

    /** RP-11: checks, failures (failed or blocked) and fraud attempts per device model, OS and SDK version. */
    private fun deviceHealth(tenant: String, p: ReportPeriod, merchant: String?): Table {
        ReportPeriod.noMerchant(merchant)
        val rows =
            jdbc
                .sql(
                    """
                    SELECT device_model, os_version, sdk_version, count(*) AS n,
                           count(*) FILTER (WHERE result IN ('failed', 'blocked')) AS failed,
                           count(*) FILTER (WHERE fraud_type IS NOT NULL) AS fraud
                    FROM face_checks
                    WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end
                    GROUP BY 1, 2, 3 ORDER BY device_model COLLATE "C", os_version COLLATE "C", sdk_version COLLATE "C"
                    """.trimIndent(),
                ).params(params(tenant, p))
                .query { rs, _ ->
                    val n = rs.getLong("n")
                    listOf(
                        rs.getString("device_model"),
                        rs.getString("os_version"),
                        rs.getString("sdk_version"),
                        n.toString(),
                        rs.getLong("failed").toString(),
                        rate(rs.getLong("failed"), n),
                        rs.getLong("fraud").toString(),
                    )
                }.list()
        return listOf("device_model", "os_version", "sdk_version", "checks", "failed", "fail_rate", "fraud_attempts") to rows
    }

    /**
     * RP-13: how the scores spread, per month (in the bank's time zone): the face scores in tenths
     * of 0 to 1, the risk score in tenths of 0 to 100; the top value falls in the top tenth.
     * Buckets with nothing in them are left out. Counts only, so no row describes one person.
     */
    private fun scoreDistributions(tenant: String, p: ReportPeriod, merchant: String?): Table {
        ReportPeriod.noMerchant(merchant)
        // Column names come from this list only, never from the request.
        val face = listOf("match" to "match_score", "liveness" to "liveness_score", "deepfake" to "deepfake_score")
        val parts =
            face.mapIndexed { i, (name, column) ->
                """
                SELECT to_char(created_at AT TIME ZONE :zone, 'YYYY-MM') AS month, $i AS o, '$name' AS score,
                       LEAST(floor(CAST($column AS NUMERIC) * 10), 9) AS b
                FROM face_checks
                WHERE tenant_id = :tenant AND created_at >= :start AND created_at < :end AND $column IS NOT NULL
                """.trimIndent()
            } +
                """
                SELECT to_char(assessed_at AT TIME ZONE :zone, 'YYYY-MM'), ${face.size}, 'fraud_score', LEAST(floor(score / 10), 9)
                FROM risk_assessments
                WHERE tenant_id = :tenant AND assessed_at >= :start AND assessed_at < :end
                """.trimIndent()
        val rows =
            jdbc
                .sql(
                    "SELECT month, o, score, CAST(b AS INTEGER) AS b, count(*) AS n FROM (" + parts.joinToString(" UNION ALL ") +
                        ") s GROUP BY 1, 2, 3, 4 ORDER BY 1, 2, 4",
                ).params(params(tenant, p))
                .query { rs, _ ->
                    val b = rs.getInt("b")
                    // The risk score in tens (0 to 100), a face score in tenths (0.0 to 1.0).
                    val (lo, hi) = if (rs.getString("score") == "fraud_score") "${b * 10}" to "${b * 10 + 10}" else tenth(b) to tenth(b + 1)
                    listOf(
                        rs.getString("month"),
                        rs.getString("score"),
                        lo,
                        hi,
                        rs.getLong("n").toString(),
                    )
                }.list()
        return listOf("month", "score", "bucket_from", "bucket_to", "count") to rows
    }

    private fun tenth(b: Int) = if (b == 10) "1.0" else "0.$b"

    private fun params(tenant: String, p: ReportPeriod): Map<String, Any?> = mapOf(
        "tenant" to tenant,
        "zone" to p.zone.id,
        "start" to Timestamp.from(p.start),
        "end" to Timestamp.from(p.end),
    )

    companion object {
        /** The SDK steps a refusal can name (FC-02), as `FaceChecks` records them. */
        val STEPS = listOf("capture", "geometry", "rppg", "deepfake", "match", "signing")
    }
}

/** The reports' path under `/internal/gateway`, reached only through gateway-api. The bank is X-FacePal-Tenant. */
@RestController
@RequestMapping("/internal/gateway/v1")
class ReportsController(private val reports: RiskReports) {
    @GetMapping("/reports/{reportId}")
    fun report(
        @RequestHeader("X-FacePal-Tenant") tenant: String,
        @PathVariable reportId: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(name = "time_zone", required = false, defaultValue = "Asia/Hebron") timeZone: String,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
    ): Map<String, Any?> = reports.run(tenant, reportId, from, to, timeZone, merchantId)
}
