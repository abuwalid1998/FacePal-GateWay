package example.facepal.reconciliation

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import example.facepal.kit.ApiProblem
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.io.File
import java.math.BigDecimal
import java.sql.Timestamp
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import javax.sql.DataSource

/**
 * RP-21 to RP-24 (ADR-0039), RP-08 and RP-19 (ADR-0050): gateway-v1 `getReportData` for the
 * reports dbt builds in the lakehouse (ADR-0038). Each query is a file in `resources/lakehouse`, run as written on Trino
 * (and on DuckDB by dbt/test.sh), always cut to the bank in X-FacePal-Tenant. Read only; the
 * figures are as fresh as the last build, which the answer gives as `generated_at`.
 */
class LakehouseReports(private val source: () -> DataSource?, private val tenants: (String) -> Boolean) {
    fun run(tenant: String, reportId: String, from: String?, to: String?, timeZone: String, merchantId: String?): Map<String, Any?> {
        val sql = QUERIES[reportId] ?: throw ApiProblem(HttpStatus.NOT_FOUND, "NOT_FOUND", "no such report")
        if (!tenants(tenant)) throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "no such bank in this cell")
        val (f, t) = period(from, to, timeZone)
        if (merchantId != null && (reportId !in BY_MERCHANT || !MERCHANT.matches(merchantId))) {
            bad("merchant_id is mer_ and letters or digits, for ${BY_MERCHANT.joinToString()} only")
        }
        val monthly = reportId in MONTHLY
        val values =
            mapOf(
                "bank" to tenant,
                "from" to (if (monthly) f.withDayOfMonth(1) else f).toString(),
                "to" to t.toString(),
                "merchant" to (merchantId ?: ""),
            )
        val ds = source() ?: throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "LAKEHOUSE_NOT_CONFIGURED", "reports are not served here")
        ds.connection.use { c ->
            val builtAt = builtAt(c)
            val (text, names) = bind(sql)
            c.prepareStatement(text).use { ps ->
                names.forEachIndexed { i, n -> ps.setString(i + 1, values.getValue(n)) }
                ps.executeQuery().use { rs ->
                    val md = rs.metaData
                    val labels = (1..md.columnCount).map { md.getColumnLabel(it).lowercase() }
                    // A rate kept in ten-thousandths (`_e4`) is served as a four-digit decimal string.
                    val columns = labels.map { it.removeSuffix(E4) }
                    val rows = mutableListOf<List<String?>>()
                    while (rs.next()) {
                        if (rows.size == MAX_ROWS) break
                        rows += labels.indices.map { i ->
                            val v = rs.getObject(i + 1)
                            if (labels[i].endsWith(E4) && v != null) e4(v) else cell(v)
                        }
                    }
                    return mapOf(
                        "report_id" to reportId,
                        "from" to f.toString(),
                        "to" to t.toString(),
                        "time_zone" to timeZone,
                        "generated_at" to builtAt.truncatedTo(ChronoUnit.SECONDS).toString(),
                        "columns" to columns,
                        "rows" to rows,
                    )
                }
            }
        }
    }

    /**
     * ME-01 (ADR-0044): gateway-v1 `listMerchantActivity`, one billing month of the bank's merchants
     * from dbt's rpt_merchant_activity (the merchant statement's lines). Counts are integers, money
     * decimal strings, the refund rate a four-digit decimal; no rate or level for a month without
     * payments. ME-02 (ADR-0063): the EX-08 disputes opened in the month, and their rate the same way.
     */
    fun merchantActivity(tenant: String, month: String): Map<String, Any?> {
        if (!MONTH.matches(month)) bad("month is like 2026-12")
        if (!tenants(tenant)) throw ApiProblem(HttpStatus.NOT_FOUND, "TENANT_NOT_FOUND", "no such bank in this cell")
        val ds = source() ?: throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "LAKEHOUSE_NOT_CONFIGURED", "reports are not served here")
        ds.connection.use { c ->
            val builtAt = builtAt(c)
            val (text, names) = bind(MERCHANT_ACTIVITY)
            val values = mapOf("bank" to tenant, "month" to "$month-01")
            c.prepareStatement(text).use { ps ->
                names.forEachIndexed { i, n -> ps.setString(i + 1, values.getValue(n)) }
                ps.executeQuery().use { rs ->
                    val items = mutableListOf<Map<String, Any?>>()
                    while (rs.next() && items.size < MAX_MERCHANTS) {
                        items +=
                            linkedMapOf(
                                "merchant_id" to rs.getString("merchant_id"),
                                "currency" to rs.getString("currency"),
                                "payments" to (rs.getObject("payments") as Number).toInt(),
                                "payment_value" to cell(rs.getObject("payment_value")),
                                "refunds" to (rs.getObject("refunds") as Number).toInt(),
                                "refund_value" to cell(rs.getObject("refund_value")),
                                "fees" to cell(rs.getObject("fees")),
                                "net" to cell(rs.getObject("net")),
                                "refund_rate" to rs.getObject("refund_rate_e4")?.let(::e4),
                                "risk_level" to rs.getString("risk_level"),
                                "disputes" to (rs.getObject("disputes") as Number).toInt(),
                                "dispute_rate" to rs.getObject("dispute_rate_e4")?.let(::e4),
                            ).filterValues { it != null }
                    }
                    return mapOf("month" to month, "generated_at" to builtAt.truncatedTo(ChronoUnit.SECONDS).toString(), "items" to items)
                }
            }
        }
    }

    private fun builtAt(c: java.sql.Connection): Instant = c.createStatement().use { s ->
        s.executeQuery("select built_at from reports.report_built").use { rs ->
            if (rs.next()) instant(rs.getObject(1)) else null
        }
    } ?: throw ApiProblem(HttpStatus.SERVICE_UNAVAILABLE, "REPORTS_NOT_BUILT", "the reports have not been built yet")

    companion object {
        private val MERCHANT_ACTIVITY = LakehouseReports::class.java.getResource("/lakehouse/merchant-activity.sql")!!.readText()
        private val MONTH = Regex("^[0-9]{4}-(0[1-9]|1[0-2])$")

        /** A bank's merchants in one month; more than this is a sign of a wrong query, not a page. */
        private const val MAX_MERCHANTS = 50_000
        val REPORTS = listOf("RP-08", "RP-19", "RP-21", "RP-22", "RP-23", "RP-24")
        private val MONTHLY = setOf("RP-08", "RP-19", "RP-23", "RP-24")

        /** The reports a `merchant_id` may cut to one merchant. */
        private val BY_MERCHANT = setOf("RP-08", "RP-19", "RP-23")
        private const val E4 = "_e4"
        private val QUERIES = REPORTS.associateWith { LakehouseReports::class.java.getResource("/lakehouse/$it.sql")!!.readText() }
        private val MERCHANT = Regex("^mer_[0-9A-Za-z]{1,40}$")
        private val NAME = Regex(":([a-z]+)\\b")

        /** One more than the dashboard keeps, so it can refuse a period that is too long (TOO_MANY_ROWS). */
        private const val MAX_ROWS = 100_001

        /** Comment lines dropped, then `:name` to `?` in order of appearance (dbt/check_served.py does the same). */
        fun bind(sql: String): Pair<String, List<String>> {
            val body = sql.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
            return body.replace(NAME, "?") to NAME.findAll(body).map { it.groupValues[1] }.toList()
        }

        /** Every cell a string: decimals as written (never a float), dates as ISO dates. */
        fun cell(v: Any?): String? = when (v) {
            null -> null
            is BigDecimal -> v.toPlainString()
            is Float, is Double -> error("a floating point column in a report")
            else -> v.toString()
        }

        /** Ten-thousandths, an integer column, as a four-digit decimal string: 3333 is "0.3333". */
        fun e4(v: Any): String = BigDecimal.valueOf((v as Number).toLong(), 4).toPlainString()

        private fun instant(v: Any?): Instant? = when (v) {
            is Timestamp -> v.toInstant()
            is OffsetDateTime -> v.toInstant()
            is ZonedDateTime -> v.toInstant()
            is Instant -> v
            else -> null
        }

        private fun period(from: String?, to: String?, timeZone: String): Pair<LocalDate, LocalDate> {
            try {
                ZoneId.of(timeZone)
            } catch (e: DateTimeException) {
                bad("unknown time zone")
            }
            if (from == null || to == null) bad("from and to are dates like 2026-12-01")
            val (f, t) =
                try {
                    LocalDate.parse(from) to LocalDate.parse(to)
                } catch (e: DateTimeParseException) {
                    bad("from and to are dates like 2026-12-01")
                }
            if (t.isBefore(f) || ChronoUnit.DAYS.between(f, t) > 400) bad("to is on or after from, and at most 400 days later")
            return f to t
        }

        private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)

        /** A small read-only pool, opened on first use; none when no lakehouse is configured (local runs). */
        fun pool(p: ReconciliationProperties.Lakehouse): () -> DataSource? {
            if (p.url.isBlank()) return { null }
            val ds by lazy {
                HikariDataSource(
                    HikariConfig().apply {
                        jdbcUrl = p.url
                        username = p.user
                        password = if (p.passwordFile.isBlank()) null else File(p.passwordFile).readText().trim()
                        maximumPoolSize = 4
                        poolName = "lakehouse"
                        initializationFailTimeout = -1
                    },
                )
            }
            return { ds }
        }
    }
}

@RestController
@RequestMapping("/internal/gateway/v1/reports")
class LakehouseReportsController(private val reports: LakehouseReports) {
    @GetMapping("/{reportId}")
    fun report(
        @RequestHeader(ReconciliationController.TENANT) tenant: String,
        @PathVariable reportId: String,
        @RequestParam(required = false) from: String?,
        @RequestParam(required = false) to: String?,
        @RequestParam(name = "time_zone", defaultValue = "Asia/Hebron") timeZone: String,
        @RequestParam(name = "merchant_id", required = false) merchantId: String?,
    ): Map<String, Any?> = reports.run(tenant, reportId, from, to, timeZone, merchantId)
}

/** ME-01 (ADR-0044): gateway-v1 `listMerchantActivity`, through gateway-api only. */
@RestController
@RequestMapping("/internal/gateway/v1/merchant-activity")
class MerchantActivityController(private val reports: LakehouseReports) {
    @GetMapping
    fun activity(
        @RequestHeader(ReconciliationController.TENANT) tenant: String,
        @RequestParam(required = false) month: String?,
    ): Map<String, Any?> = reports.merchantActivity(tenant, month ?: "")
}
