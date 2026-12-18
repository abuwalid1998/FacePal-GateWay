package example.facepal.kit

import org.springframework.http.HttpStatus
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

/**
 * gateway-v1 `getReportData`'s period (RP-F1, ADR-0030, ADR-0050): two dates read in the bank's
 * time zone, `from` to the end of `to`, at most 400 days apart. Shared by every service that
 * serves a report, so a period means the same thing in all of them.
 */
data class ReportPeriod(val from: LocalDate, val to: LocalDate, val zone: ZoneId) {
    val start: Instant get() = from.atStartOfDay(zone).toInstant()
    val end: Instant get() = to.plusDays(1).atStartOfDay(zone).toInstant()

    companion object {
        const val MAX_DAYS = 400L
        private val MERCHANT = Regex("^mer_[0-9A-Za-z]{1,40}$")

        fun parse(from: String?, to: String?, timeZone: String): ReportPeriod {
            val zone =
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
            if (t.isBefore(f) || ChronoUnit.DAYS.between(f, t) > MAX_DAYS) bad("to is on or after from, and at most 400 days later")
            return ReportPeriod(f, t, zone)
        }

        /** [n] of [of] as a 4-decimal string, by integer arithmetic; null when there is nothing to divide. */
        fun rate(n: Long, of: Long): String? {
            if (of <= 0) return null
            return BigDecimal(n).divide(BigDecimal(of), 4, RoundingMode.HALF_UP).toPlainString()
        }

        /** A merchant filter, checked before it reaches any query. */
        fun merchant(id: String?) {
            if (id != null && !MERCHANT.matches(id)) bad("merchant_id is mer_ and letters or digits")
        }

        /** For a report that is not cut by merchant: a filter would silently mean nothing. */
        fun noMerchant(id: String?) {
            if (id != null) bad("this report is not cut by merchant")
        }

        private fun bad(detail: String): Nothing = throw ApiProblem(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail)
    }
}
