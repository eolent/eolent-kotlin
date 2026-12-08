package com.eolentislabs.eolent.scheduler

import de.focus_shift.jollyday.core.HolidayCalendar
import de.focus_shift.jollyday.core.HolidayManager
import de.focus_shift.jollyday.core.HolidayType
import de.focus_shift.jollyday.core.ManagerParameters
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.Year
import java.time.temporal.TemporalAdjusters
import java.util.concurrent.ConcurrentHashMap

/**
 * The public holidays of the countries of the built-in calendars, from Jollyday: the one class that uses it, so no
 * Jollyday type is public and the library can be replaced behind it (hub ADR 0014, row Jollyday).
 */
internal class PublicHolidays private constructor(
    private val manager: HolidayManager,
    /** Holidays the library leaves out, by year: Eolent's own rules, pinned by the same test as the library's days. */
    private val added: (Int) -> Set<LocalDate> = { emptySet() },
) {
    private val byYear = ConcurrentHashMap<Int, Set<LocalDate>>()

    /** Whether [date] is a public holiday on its observed day. */
    fun isHoliday(date: LocalDate): Boolean =
        // An observed day can fall in the year before its holiday (New Year's Day 2028 is observed on 31 December 2027).
        date in holidays(date.year) || date in holidays(date.year + 1)

    /** The public holidays observed in [year] (and, for the year's last days, those of the next year observed in it). */
    fun holidaysIn(year: Int): Set<LocalDate> = (holidays(year) + holidays(year + 1)).filter { it.year == year }.toSortedSet()

    private fun holidays(year: Int): Set<LocalDate> =
        byYear.computeIfAbsent(year) {
            manager
                .getHolidays(Year.of(year))
                .filter { it.type == HolidayType.PUBLIC_HOLIDAY }
                .map { it.date } // the observed day; actualDate is the nominal one
                .toSet() + added(year)
        }

    companion object {
        /** Czechia: the state and other holidays of Act No. 245/2000 Coll.; a holiday on a weekend is not moved. */
        val CZ: PublicHolidays by lazy {
            PublicHolidays(
                HolidayManager.getInstance(ManagerParameters.create(HolidayCalendar.CZECH_REPUBLIC)),
            )
        }

        /** The United States: the federal holidays of 5 U.S.C. 6103 on their observed days; no state holidays. */
        val US: PublicHolidays by lazy {
            PublicHolidays(HolidayManager.getInstance(ManagerParameters.create(HolidayCalendar.UNITED_STATES))) { year ->
                // Jollyday 2.25.0 has Columbus Day only in some states' calendars, while 5 U.S.C. 6103 makes it a federal
                // holiday: the second Monday in October, which never needs moving to an observed day.
                setOf(LocalDate.of(year, Month.OCTOBER, 1).with(TemporalAdjusters.dayOfWeekInMonth(2, DayOfWeek.MONDAY)))
            }
        }
    }
}
