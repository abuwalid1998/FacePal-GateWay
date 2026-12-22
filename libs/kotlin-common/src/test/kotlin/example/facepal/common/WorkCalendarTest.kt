package example.facepal.common

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** BR-13 (ADR-0070): a week of Sunday to Thursday, 08:00 to 16:00 in Hebron, Christmas Day 2026 and 1 January off. */
class WorkCalendarTest {
    private val week = listOf("SUN", "MON", "TUE", "WED", "THU")
    private val c = WorkCalendar.of("Asia/Hebron", week, listOf("2026-12-27", "2027-01-03"), "08:00", "16:00")

    // Winter time in Hebron is UTC+2: 08:00 is 06:00Z and 16:00 is 14:00Z.
    private fun after(from: String, minutes: Long) = c.plusWorking(Instant.parse(from), Duration.ofMinutes(minutes)).toString()

    @Test
    fun `BR-13 working time runs only while the bank is open`() {
        assertThat(after("2026-12-22T09:00:00Z", 15)).isEqualTo("2026-12-22T09:15:00Z")
        assertThat(after("2026-12-22T04:00:00Z", 15)).describedAs("before opening").isEqualTo("2026-12-22T06:15:00Z")
        assertThat(after("2026-12-22T13:50:00Z", 15)).describedAs("over the night").isEqualTo("2026-12-23T06:05:00Z")
        assertThat(after("2026-12-22T13:50:00Z", 10)).describedAs("to the close exactly").isEqualTo("2026-12-22T14:00:00Z")
        assertThat(after("2026-12-22T14:00:00Z", 0)).describedAs("closed at the close").isEqualTo("2026-12-23T06:00:00Z")
        assertThat(after("2026-12-22T06:00:00Z", 16 * 60)).describedAs("two whole days").isEqualTo("2026-12-23T14:00:00Z")
    }

    @Test
    fun `BR-13 weekends and holidays do not count`() {
        // Thursday after close: Friday and Saturday are the weekend and Sunday the 27th a holiday.
        assertThat(after("2026-12-24T15:00:00Z", 15)).isEqualTo("2026-12-28T06:15:00Z")
        assertThat(c.endOfBusinessDay(Instant.parse("2026-12-24T09:00:00Z"), 1)).isEqualTo(Instant.parse("2026-12-28T14:00:00Z"))
        assertThat(c.endOfBusinessDay(Instant.parse("2026-12-22T09:00:00Z"), 3)).isEqualTo(Instant.parse("2026-12-28T14:00:00Z"))
        assertThat(c.isOpen(Instant.parse("2026-12-27T09:00:00Z"))).isFalse()
        assertThat(c.isOpen(Instant.parse("2026-12-28T06:00:00Z"))).isTrue()
        assertThat(c.isOpen(Instant.parse("2026-12-28T14:00:00Z"))).isFalse()
    }

    @Test
    fun `BR-13 the hours are the bank's own when its clocks change`() {
        val everyDay = WorkCalendar.of("Europe/Berlin", listOf("SAT", "SUN", "MON"), emptyList(), "08:00", "16:00")
        // Berlin springs forward on 28 March 2027: Saturday closes at 15:00Z, Sunday opens at 06:00Z.
        assertThat(everyDay.plusWorking(Instant.parse("2027-03-27T14:30:00Z"), Duration.ofHours(1)))
            .isEqualTo(Instant.parse("2027-03-28T06:30:00Z"))
    }

    @Test
    fun `BR-13 a malformed calendar is refused by the field's name`() {
        fun refused(field: String, make: () -> WorkCalendar) =
            assertThatThrownBy { make() }.isInstanceOf(IllegalArgumentException::class.java).hasMessageContaining(field)
        refused("time_zone") { WorkCalendar.of("Mars/Olympus", week, emptyList(), "08:00", "16:00") }
        refused("business_days") { WorkCalendar.of("Asia/Hebron", listOf("SUNDAY"), emptyList(), "08:00", "16:00") }
        refused("business_days") { WorkCalendar.of("Asia/Hebron", emptyList(), emptyList(), "08:00", "16:00") }
        refused("business_days") { WorkCalendar.of("Asia/Hebron", listOf("SUN", "SUN"), emptyList(), "08:00", "16:00") }
        refused("holidays") { WorkCalendar.of("Asia/Hebron", week, listOf("2026-02-30"), "08:00", "16:00") }
        refused("work_start") { WorkCalendar.of("Asia/Hebron", week, emptyList(), "8:00", "16:00") }
        refused("work_end") { WorkCalendar.of("Asia/Hebron", week, emptyList(), "08:00", "24:00") }
        refused("work_end") { WorkCalendar.of("Asia/Hebron", week, emptyList(), "16:00", "08:00") }
    }
}
