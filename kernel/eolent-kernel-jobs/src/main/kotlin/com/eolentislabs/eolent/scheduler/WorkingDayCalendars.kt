package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.jobs.BuiltInCalendars
import com.eolentislabs.eolent.kernel.jobs.CalendarRegistration
import com.eolentislabs.eolent.kernel.jobs.HolidayKind
import com.eolentislabs.eolent.kernel.jobs.HolidayOverrides
import com.eolentislabs.eolent.kernel.jobs.WorkingDayCalendar
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.UUID

/**
 * The working-day calendars of an application: the built-in ones of hub `spec/jobs.md` section 6 and those the application
 * registers, with the tenants' holiday overrides on top.
 */
public class WorkingDayCalendars(
    registrations: List<CalendarRegistration> = emptyList(),
    private val overrides: HolidayOverrides = HolidayOverrides.NONE,
) {
    private val calendars: Map<String, WorkingDayCalendar>

    init {
        val own = registrations.groupBy { it.name }
        own
            .filterValues { it.size > 1 }
            .keys
            .firstOrNull()
            ?.let { error("The calendar \"$it\" is registered more than once.") }
        calendars = BUILT_IN + own.mapValues { it.value.single().calendar }
    }

    /** The names of every calendar, built-in and registered. */
    public val names: Set<String> get() = calendars.keys

    public fun isKnown(name: String): Boolean = name in calendars

    /**
     * Whether [date] is a working day in [calendar]; with a [tenantId] (the run of a `perTenant` or `boundTenant` job) that
     * tenant's override of the day decides first.
     */
    public fun isWorkingDay(
        calendar: String,
        date: LocalDate,
        tenantId: UUID? = null,
    ): Boolean {
        val found = calendars[calendar] ?: throw IllegalArgumentException("The calendar \"$calendar\" is not registered.")
        return when (tenantId?.let { overrides.find(it, calendar, date) }) {
            HolidayKind.ADD -> false
            HolidayKind.REMOVE -> true
            null -> found.isWorkingDay(date)
        }
    }

    internal companion object {
        private val MONDAY_TO_FRIDAY = WorkingDayCalendar { it.dayOfWeek != DayOfWeek.SATURDAY && it.dayOfWeek != DayOfWeek.SUNDAY }

        private fun withoutHolidays(holidays: () -> PublicHolidays) =
            WorkingDayCalendar { MONDAY_TO_FRIDAY.isWorkingDay(it) && !holidays().isHoliday(it) }

        val BUILT_IN: Map<String, WorkingDayCalendar> =
            mapOf(
                BuiltInCalendars.WORKING_DAYS to MONDAY_TO_FRIDAY,
                BuiltInCalendars.WORKING_DAYS_CZ to withoutHolidays { PublicHolidays.CZ },
                BuiltInCalendars.WORKING_DAYS_US to withoutHolidays { PublicHolidays.US },
            )
    }
}
