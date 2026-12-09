package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.jobs.BuiltInCalendars
import com.eolentislabs.eolent.kernel.jobs.CalendarRegistration
import com.eolentislabs.eolent.kernel.jobs.HolidayKind
import com.eolentislabs.eolent.kernel.jobs.HolidayOverrides
import com.eolentislabs.eolent.kernel.jobs.WorkingDayCalendar
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.json.JsonMapper
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID

class WorkingDayCalendarsTest {
    private val calendars = WorkingDayCalendars()

    /**
     * The holidays of each country calendar equal the hub's pinned lists (`conformance/data/holidays.json`, copied to
     * hub-spec): a library update that changes a day fails here and is reviewed (hub ADR 0019, decision 5).
     */
    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pinned")
    fun `the holidays equal the hub's pinned list`(
        calendar: String,
        year: Int,
        dates: List<LocalDate>,
    ) {
        val holidays = if (calendar == BuiltInCalendars.WORKING_DAYS_CZ) PublicHolidays.CZ else PublicHolidays.US
        assertThat(holidays.holidaysIn(year)).containsExactlyElementsOf(dates.sorted())
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("pinned")
    fun `every day of the year is a working day exactly when it is a weekday and not pinned`(
        calendar: String,
        year: Int,
        dates: List<LocalDate>,
    ) {
        var day = LocalDate.of(year, 1, 1)
        while (day.year == year) {
            val weekday = day.dayOfWeek != DayOfWeek.SATURDAY && day.dayOfWeek != DayOfWeek.SUNDAY
            assertThat(calendars.isWorkingDay(calendar, day)).describedAs("$calendar $day").isEqualTo(weekday && day !in dates)
            day = day.plusDays(1)
        }
    }

    @Test
    fun `New Year's Day 2028 is observed on Friday 31 December 2027 in the US`() {
        assertThat(calendars.isWorkingDay(BuiltInCalendars.WORKING_DAYS_US, LocalDate.of(2027, 12, 31))).isFalse()
        assertThat(calendars.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, LocalDate.of(2027, 12, 31))).isTrue()
    }

    @Test
    fun `workingDays is Monday to Friday, holidays included`() {
        assertThat(calendars.isWorkingDay("workingDays", LocalDate.of(2026, 12, 24))).isTrue()
        assertThat(calendars.isWorkingDay("workingDays", LocalDate.of(2026, 12, 26))).isFalse()
    }

    @Test
    fun `a tenant's override decides for that tenant only`() {
        val alpha = UUID.randomUUID()
        val beta = UUID.randomUUID()
        val friday = LocalDate.of(2026, 12, 11)
        val christmasEve = LocalDate.of(2026, 12, 24)
        val overrides =
            HolidayOverrides { tenant, calendar, date ->
                when {
                    tenant != alpha || calendar != BuiltInCalendars.WORKING_DAYS_CZ -> null
                    date == friday -> HolidayKind.ADD
                    date == christmasEve -> HolidayKind.REMOVE
                    else -> null
                }
            }
        val withOverrides = WorkingDayCalendars(overrides = overrides)
        assertThat(withOverrides.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, friday, alpha)).isFalse()
        assertThat(withOverrides.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, christmasEve, alpha)).isTrue()
        assertThat(withOverrides.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, friday, beta)).isTrue()
        assertThat(withOverrides.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, christmasEve, beta)).isFalse()
        // Without a tenant (a host job) the overrides do not apply.
        assertThat(withOverrides.isWorkingDay(BuiltInCalendars.WORKING_DAYS_CZ, friday)).isTrue()
    }

    @Test
    fun `an application registers its own calendars, never under a reserved name or twice`() {
        val company = WorkingDayCalendars(listOf(CalendarRegistration("company:prague", WorkingDayCalendar { it.dayOfMonth != 1 })))
        assertThat(company.isKnown("company:prague")).isTrue()
        assertThat(company.isWorkingDay("company:prague", LocalDate.of(2026, 6, 1))).isFalse()
        assertThatThrownBy { CalendarRegistration("workingDays:SK", WorkingDayCalendar { true }) }
            .isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            CalendarRegistration(
                "Company",
                WorkingDayCalendar { true },
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
        assertThatThrownBy {
            WorkingDayCalendars(List(2) { CalendarRegistration("company", WorkingDayCalendar { true }) })
        }.isInstanceOf(IllegalStateException::class.java)
        assertThatThrownBy {
            calendars.isWorkingDay(
                "unknown",
                LocalDate.of(2026, 1, 1),
            )
        }.isInstanceOf(IllegalArgumentException::class.java)
    }

    companion object {
        @JvmStatic
        fun pinned(): List<Array<Any>> {
            val stream =
                WorkingDayCalendarsTest::class.java.getResourceAsStream("/hub-spec/holidays.json") ?: error("holidays.json is missing")
            val calendars = stream.use { JsonMapper.builder().build().readTree(it) }.get("calendars")
            return calendars.properties().flatMap { (calendar, years) ->
                years.properties().map { (year, days) ->
                    arrayOf<Any>(calendar, year.toInt(), days.values().map { LocalDate.parse(it.get("date").stringValue()) })
                }
            }
        }
    }
}
