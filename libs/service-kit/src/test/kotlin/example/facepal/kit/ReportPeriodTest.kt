package example.facepal.kit

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.http.HttpStatus
import java.time.Instant

/** gateway-v1 `getReportData`'s period, shared by every service that serves reports (ADR-0030, ADR-0050). */
class ReportPeriodTest {
    @Test
    fun `RP-F1 a period is two dates in the bank's time zone, at most 400 days apart`() {
        val p = ReportPeriod.parse("2027-03-10", "2027-03-11", "Asia/Hebron")
        assertEquals(Instant.parse("2027-03-09T22:00:00Z"), p.start)
        assertEquals(Instant.parse("2027-03-11T22:00:00Z"), p.end)
        for ((from, to, zone) in listOf(
            Triple(null, "2027-03-10", "UTC"),
            Triple("2027-03-10", "2027-03-09", "UTC"),
            Triple("2026-01-01", "2027-03-10", "UTC"),
            Triple("x", "y", "UTC"),
            Triple("2027-03-10", "2027-03-10", "Mars/Base"),
        )) {
            val e = assertThrows<ApiProblem> { ReportPeriod.parse(from, to, zone) }
            assertEquals(HttpStatus.BAD_REQUEST, e.status)
        }
    }

    @Test
    fun `RP-F1 rates are 4-decimal strings by integer arithmetic, null when there is nothing to divide`() {
        assertEquals("0.3333", ReportPeriod.rate(1, 3))
        assertEquals("1.0000", ReportPeriod.rate(7, 7))
        assertNull(ReportPeriod.rate(0, 0))
    }

    @Test
    fun `RP-F1 a merchant filter is a merchant ID, and a report not cut by merchant refuses one`() {
        ReportPeriod.merchant("mer_001")
        assertThrows<ApiProblem> { ReportPeriod.merchant("x' OR 1=1") }
        assertThrows<ApiProblem> { ReportPeriod.noMerchant("mer_001") }
        ReportPeriod.noMerchant(null)
    }
}
