package com.eolentislabs.eolent.scheduler

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.scheduling.support.CronExpression
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** The cases of eolent-dotnet's JobScheduleTests, so both stacks place the same occurrences (hub spec/jobs.md section 3). */
class JobScheduleTest {
    @Test
    fun `a daily schedule runs at its local time in its zone`() {
        val schedule = JobSchedule.parse("45 14 * * *", "Europe/Prague")
        assertThat(schedule.between(at("2026-12-07T00:00:00Z"), at("2026-12-09T00:00:00Z")).toList())
            .containsExactly(at("2026-12-07T13:45:00Z"), at("2026-12-08T13:45:00Z"))
    }

    @ParameterizedTest
    @CsvSource(
        "Europe/Prague, 2026-03-28T00:00:00Z, 30 2 * * *, 2026-03-28T01:30:00Z 2026-03-29T01:00:00Z 2026-03-30T00:30:00Z",
        "America/New_York, 2026-03-07T00:00:00Z, 30 2 * * *, 2026-03-07T07:30:00Z 2026-03-08T07:00:00Z 2026-03-09T06:30:00Z",
    )
    fun `an occurrence in the spring gap runs at the first instant after it`(
        zone: String,
        from: String,
        cron: String,
        expected: String,
    ) {
        val schedule = JobSchedule.parse(cron, zone)
        assertThat(schedule.between(at(from), at(from).plusSeconds(THREE_DAYS)).take(3).toList()).containsExactlyElementsOf(times(expected))
    }

    @ParameterizedTest
    @CsvSource(
        "Europe/Prague, 2026-10-24T00:00:00Z, 30 2 * * *, 2026-10-24T00:30:00Z 2026-10-25T00:30:00Z 2026-10-26T01:30:00Z",
        "America/New_York, 2026-10-31T00:00:00Z, 30 1 * * *, 2026-10-31T05:30:00Z 2026-11-01T05:30:00Z 2026-11-02T06:30:00Z",
    )
    fun `an occurrence in the repeated hour runs once, at its first instance`(
        zone: String,
        from: String,
        cron: String,
        expected: String,
    ) {
        val schedule = JobSchedule.parse(cron, zone)
        assertThat(schedule.between(at(from), at(from).plusSeconds(THREE_DAYS)).take(3).toList()).containsExactlyElementsOf(times(expected))
    }

    @Test
    fun `an interval schedule runs at each local time that exists, once`() {
        val schedule = JobSchedule.parse("*/30 1-3 * * *", "Europe/Prague")
        // Spring: 02:00 and 02:30 do not exist; they fall on 03:00, which is a time of its own.
        assertThat(schedule.between(at("2026-03-28T23:00:00Z"), at("2026-03-29T03:00:00Z")).toList())
            .containsExactlyElementsOf(times("2026-03-29T00:00:00Z 2026-03-29T00:30:00Z 2026-03-29T01:00:00Z 2026-03-29T01:30:00Z"))
        // Autumn: 02:00 and 02:30 happen twice and run at their first instance only.
        assertThat(schedule.between(at("2026-10-24T22:30:00Z"), at("2026-10-25T03:00:00Z")).toList())
            .containsExactlyElementsOf(
                times(
                    "2026-10-24T23:00:00Z 2026-10-24T23:30:00Z 2026-10-25T00:00:00Z " +
                        "2026-10-25T00:30:00Z 2026-10-25T02:00:00Z 2026-10-25T02:30:00Z",
                ),
            )
    }

    @Test
    fun `an hourly schedule runs once in the repeated hour`() {
        val schedule = JobSchedule.parse("0 * * * *", "Europe/Prague")
        assertThat(schedule.between(at("2026-10-24T22:30:00Z"), at("2026-10-25T02:30:00Z")).toList())
            .containsExactlyElementsOf(times("2026-10-24T23:00:00Z 2026-10-25T00:00:00Z 2026-10-25T02:00:00Z"))
    }

    @Test
    fun `an occurrence after a time in the second instance of the repeated hour is the next local time`() {
        val schedule = JobSchedule.parse("*/15 * * * *", "Europe/Prague")
        // 01:30Z is 02:30 local for the second time; 02:45 local happened at 00:45Z already, so the next is 03:00 local.
        assertThat(schedule.nextAfter(at("2026-10-25T01:30:00Z"))).isEqualTo(at("2026-10-25T02:00:00Z"))
    }

    @Test
    fun `Sunday is day zero and day seven, and names read as numbers`() {
        val from = at("2026-12-07T00:00:00Z")
        val sundays = listOf("0 6 * * 0", "0 6 * * 7", "0 6 * * SUN", "0 6 * * 6-7").map { JobSchedule.parse(it).nextAfter(from) }
        assertThat(sundays.take(3)).allMatch { it == at("2026-12-13T06:00:00Z") }
        assertThat(sundays[3]).isEqualTo(at("2026-12-12T06:00:00Z"))
        assertThat(JobSchedule.parse("0 6 * JUL MON-FRI").nextAfter(from)).isEqualTo(at("2027-07-01T06:00:00Z"))
    }

    @Test
    fun `a restricted day of month and day of week match either, as in classic cron`() {
        val schedule = JobSchedule.parse("0 6 13 * 5")
        // Fridays and the 13th: Friday 11, Sunday 13, Friday 18 December 2026.
        assertThat(schedule.between(at("2026-12-10T00:00:00Z"), at("2026-12-19T00:00:00Z")).toList())
            .containsExactlyElementsOf(times("2026-12-11T06:00:00Z 2026-12-13T06:00:00Z 2026-12-18T06:00:00Z"))
        // A day of month with * in the day of week: both must hold (every day of the month is a match of *).
        assertThat(JobSchedule.parse("0 6 13 * *").nextAfter(at("2026-12-10T00:00:00Z"))).isEqualTo(at("2026-12-13T06:00:00Z"))
    }

    @Test
    fun `the latest occurrence skips days that are not working days and looks back in windows`() {
        val schedule = JobSchedule.parse("45 14 * * *", "Europe/Prague")
        val calendars = WorkingDayCalendars()
        val workingCz = { date: java.time.LocalDate -> calendars.isWorkingDay("workingDays:CZ", date) }
        // Saturday 26 December 2026: the latest Czech working day before it is Wednesday 23 (24 to 26 are holidays).
        assertThat(schedule.latestBetween(at("2026-12-01T00:00:00Z"), at("2026-12-26T20:00:00Z"), workingCz))
            .isEqualTo(at("2026-12-23T13:45:00Z"))
        assertThat(schedule.latestBetween(at("2026-12-23T13:45:00Z"), at("2026-12-26T20:00:00Z"), workingCz)).isNull()
        // A yearly expression far in the past is still found; one minute every minute does not walk years.
        assertThat(JobSchedule.parse("0 0 29 2 *").latestBetween(at("2000-01-01T00:00:00Z"), at("2026-12-08T00:00:00Z")))
            .isEqualTo(at("2024-02-29T00:00:00Z"))
        assertThat(JobSchedule.parse("* * * * *").latestBetween(at("2000-01-01T00:00:00Z"), at("2026-12-08T00:00:30Z")))
            .isEqualTo(at("2026-12-08T00:00:00Z"))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "0 0 * * * *", "0 0 L * *", "0 0 15W * *", "0 0 * * 5#2", "0 0 ? * *", "@daily", "0  0 * * *", "0 0 * * FOO", "60 0 * * *",
        ],
    )
    fun `only the contract's syntax is read`(cron: String) {
        assertThatThrownBy { JobSchedule.parse(cron) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `the time zone is an IANA name`() {
        assertThatThrownBy { JobSchedule.parse("0 0 * * *", "+01:00") }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy { JobSchedule.parse("0 0 * * *", "Mars/Olympus") }.isInstanceOf(IllegalArgumentException::class.java)
    }

    /**
     * What Spring's CronExpression does on a zoned time line at the changes, pinned so a library update that changes it is
     * seen: Eolent does not rely on it (it evaluates local date-times), but this is the behaviour the filter replaces.
     */
    @Test
    fun `Spring's own handling of the daylight-saving changes is as recorded`() {
        val prague = ZoneId.of("Europe/Prague")
        val daily = CronExpression.parse("0 30 2 * * *")
        // Spring skips a time in the gap: the next 02:30 is the following day's, where the contract runs it at 03:00.
        assertThat(daily.next(ZonedDateTime.of(2026, 3, 29, 0, 0, 0, 0, prague))!!.toLocalDateTime())
            .isEqualTo(LocalDateTime.of(2026, 3, 30, 2, 30))
        // On a local date-time there is no daylight saving at all.
        assertThat(daily.next(LocalDateTime.of(2026, 3, 29, 0, 0))).isEqualTo(LocalDateTime.of(2026, 3, 29, 2, 30))
        assertThat(CronExpression.parse("0 0 6 * * 7").next(LocalDateTime.of(2026, 12, 7, 0, 0))!!.dayOfWeek).isEqualTo(DayOfWeek.SUNDAY)
    }

    private fun at(text: String): Instant = Instant.parse(text)

    private fun times(text: String): List<Instant> = text.split(' ').map(Instant::parse)

    private companion object {
        const val THREE_DAYS = 3L * 24 * 3600
    }
}
