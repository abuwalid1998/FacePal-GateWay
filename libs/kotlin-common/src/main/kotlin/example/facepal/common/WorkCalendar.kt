package example.facepal.common

import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/**
 * A bank's working time (BR-13, ADR-0070): its zone, business days, holidays and the hours it
 * works on a business day. Service levels the BRD gives in working hours or business days are
 * counted here; those it gives around the clock never use it.
 */
class WorkCalendar(
    val zone: ZoneId,
    val businessDays: Set<DayOfWeek>,
    val holidays: Set<LocalDate>,
    val start: LocalTime,
    val end: LocalTime,
) {
    init {
        require(businessDays.isNotEmpty()) { "business_days" }
        require(start < end) { "work_end must be after work_start" }
    }

    fun isBusinessDay(d: LocalDate): Boolean = d.dayOfWeek in businessDays && d !in holidays

    fun isOpen(at: Instant): Boolean {
        val local = at.atZone(zone)
        return isBusinessDay(local.toLocalDate()) && local.toLocalTime() >= start && local.toLocalTime() < end
    }

    /** [from] plus [work] of working time. With none, the first working moment at or after [from]. */
    fun plusWorking(from: Instant, work: Duration): Instant {
        require(!work.isNegative) { "work" }
        val at = from.atZone(zone)
        var left = work
        for (day in days(at.toLocalDate())) {
            val opens = maxOf(at, day.at(start))
            val closes = day.at(end)
            if (opens >= closes) continue
            val room = Duration.between(opens, closes)
            if (left < room || (left == room && !left.isZero)) return opens.plus(left).toInstant()
            left -= room
        }
        error("no working time within $HORIZON_DAYS days")
    }

    /** The close of business on the [n]th business day after [from]'s own day. */
    fun endOfBusinessDay(from: Instant, n: Int): Instant {
        require(n >= 1) { "n" }
        return days(from.atZone(zone).toLocalDate().plusDays(1)).drop(n - 1).first().at(end).toInstant()
    }

    private fun days(first: LocalDate): Sequence<LocalDate> =
        generateSequence(first) { it.plusDays(1) }.take(HORIZON_DAYS).filter(::isBusinessDay)

    private fun LocalDate.at(t: LocalTime): ZonedDateTime = atTime(t).atZone(zone)

    companion object {
        private const val HORIZON_DAYS = 1000
        private val DAYS = DayOfWeek.entries.associateBy { it.name.take(3) }
        private val DATE = DateTimeFormatter.ofPattern("uuuu-MM-dd").withResolverStyle(ResolverStyle.STRICT)
        private val TIME = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")

        /** From the contract's strings: MON to SUN, YYYY-MM-DD, HH:MM. The message of a refusal names the field. */
        fun of(zone: String, businessDays: List<String>, holidays: List<String>, start: String, end: String): WorkCalendar {
            require(zone in ZoneId.getAvailableZoneIds()) { "time_zone" }
            val days = businessDays.map { requireNotNull(DAYS[it]) { "business_days" } }
            require(days.toSet().size == days.size) { "business_days" }
            val dates =
                holidays.map {
                    try {
                        LocalDate.parse(it, DATE)
                    } catch (e: DateTimeParseException) {
                        throw IllegalArgumentException("holidays")
                    }
                }
            require(dates.size <= 100 && dates.toSet().size == dates.size) { "holidays" }
            require(TIME.matches(start)) { "work_start" }
            require(TIME.matches(end)) { "work_end" }
            return WorkCalendar(ZoneId.of(zone), days.toSet(), dates.toSet(), LocalTime.parse(start), LocalTime.parse(end))
        }
    }
}
