package com.eolentislabs.eolent.scheduler

import org.springframework.scheduling.support.CronExpression
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * The schedule of a job (hub `spec/jobs.md` section 3): a five-field cron expression read in an IANA time zone. The one
 * class that uses Spring's `CronExpression`, so no type of it is part of Eolent's API.
 *
 * The expression is evaluated on local date-times, which have no daylight saving, and each local occurrence is then
 * placed on the time line by Eolent, with the rule of the specification:
 * - a local time that does not exist (the clocks move forward) runs at the first instant after the gap; several such
 *   occurrences, and an occurrence at the end of the gap, are one run at that instant;
 * - a local time that happens twice (the clocks move back) runs once, at its first instance.
 *
 * As in classic cron, when both the day of month and the day of week are restricted (neither starts with `*`), a day
 * that matches either of them matches; otherwise both must match.
 */
public class JobSchedule private constructor(
    /** The expression as written. */
    public val cron: String,
    public val zone: ZoneId,
    private val expressions: List<CronExpression>,
) {
    /** The first occurrence strictly after [after], or null when there is none. */
    public fun nextAfter(after: Instant): Instant? {
        var cursor = LocalDateTime.ofInstant(after, zone)
        repeat(MAX_STEPS) {
            val local = expressions.mapNotNull { it.next(cursor) }.minOrNull() ?: return null
            val instant = place(local)
            // A local time after the cursor can still be at or before [after]: in the second instance of a repeated hour
            // (it is placed on its first), or at the end of a gap that an earlier occurrence was moved to.
            if (instant > after) return instant
            cursor = local
        }
        return null
    }

    /** The occurrences in (after, upTo], in order. */
    public fun between(
        after: Instant,
        upTo: Instant,
    ): Sequence<Instant> = generateSequence(nextAfter(after)) { nextAfter(it) }.takeWhile { it <= upTo }

    /**
     * The latest occurrence in (after, upTo] whose local date is a working day of [isWorkingDay], or null. An occurrence on
     * another day is skipped, not moved. Looks back at most [MAX_LOOK_BACK] from [upTo], in growing windows, so a job every
     * minute after a long stop does not walk every minute since and a yearly one is still found.
     */
    public fun latestBetween(
        after: Instant,
        upTo: Instant,
        isWorkingDay: (LocalDate) -> Boolean = { true },
    ): Instant? {
        if (upTo <= after) return null
        for (window in WINDOWS) {
            val start = if (Duration.between(after, upTo) <= window) after else upTo - window
            val latest = between(start, upTo).filter { isWorkingDay(localDate(it)) }.lastOrNull()
            if (latest != null || start == after) return latest
        }
        return null
    }

    /** The date of [instant] in the schedule's zone: the day a calendar is asked about. */
    public fun localDate(instant: Instant): LocalDate = LocalDate.ofInstant(instant, zone)

    private fun place(local: LocalDateTime): Instant {
        val offsets = zone.rules.getValidOffsets(local)
        return if (offsets.isEmpty()) {
            zone.rules.getTransition(local).instant
        } else {
            // In an overlap the offsets are the earlier (summer) one first: that gives the first instance.
            local.toInstant(offsets.first())
        }
    }

    override fun toString(): String = "$cron ($zone)"

    public companion object {
        /** How far back [latestBetween] looks: 12000 days, about 33 years. */
        public val MAX_LOOK_BACK: Duration = Duration.ofDays(12000)

        private val WINDOWS =
            listOf(Duration.ofHours(2), Duration.ofDays(2), Duration.ofDays(40), Duration.ofDays(400), Duration.ofDays(3000), MAX_LOOK_BACK)

        // Every local occurrence moves the cursor forward; the bound only stops an expression that cannot advance.
        private const val MAX_STEPS = 10_000

        // Numbers, three-letter names, *, lists, ranges and steps: the contract's syntax (no seconds, L, W, #, ? or macros).
        private const val VALUE = "([0-9]{1,2}|[A-Za-z]{3})"
        private const val ITEM = "(\\*|$VALUE(-$VALUE)?)(/[0-9]{1,2})?"
        private val FIELD = Regex("^$ITEM(,$ITEM)*$")
        private val NAME = Regex("[A-Za-z]{3}")

        /** Reads a schedule, or throws [IllegalArgumentException] with the reason. */
        public fun parse(
            cron: String,
            timeZone: String = "UTC",
        ): JobSchedule {
            val fields = cron.split(' ')
            require(fields.size == FIVE) {
                "The cron expression \"$cron\" must have five fields separated by single spaces " +
                    "(minute, hour, day of month, month, day of week)."
            }
            for (field in fields) {
                require(FIELD.matches(field) && NAME.findAll(field).all { it.value.uppercase() in NAMES }) {
                    "The cron expression \"$cron\" has the field \"$field\", which is not part of the contract " +
                        "(numbers, three-letter names, *, lists, ranges and steps only)."
                }
            }
            require(timeZone in ZoneId.getAvailableZoneIds()) { "The time zone \"$timeZone\" is not an IANA time zone name." }
            // Day of week 0 and 7 are both Sunday, in the contract and in Spring (a test pins it).
            val (minute, hour, dayOfMonth, month, dayOfWeek) = fields
            val sources =
                if (dayOfMonth.startsWith("*") || dayOfWeek.startsWith("*")) {
                    listOf("0 $minute $hour $dayOfMonth $month $dayOfWeek")
                } else {
                    listOf("0 $minute $hour $dayOfMonth $month *", "0 $minute $hour * $month $dayOfWeek")
                }
            val expressions =
                sources.map {
                    try {
                        CronExpression.parse(it)
                    } catch (exception: IllegalArgumentException) {
                        throw IllegalArgumentException("The cron expression \"$cron\" cannot be read: ${exception.message}", exception)
                    }
                }
            return JobSchedule(cron, ZoneId.of(timeZone), expressions)
        }

        private const val FIVE = 5

        private val NAMES =
            setOf(
                "JAN",
                "FEB",
                "MAR",
                "APR",
                "MAY",
                "JUN",
                "JUL",
                "AUG",
                "SEP",
                "OCT",
                "NOV",
                "DEC",
                "SUN",
                "MON",
                "TUE",
                "WED",
                "THU",
                "FRI",
                "SAT",
            )
    }
}
