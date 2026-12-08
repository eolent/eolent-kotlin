package com.eolentislabs.eolent.kernel.jobs

import java.time.LocalDate
import java.util.UUID

/** Decides whether a day is a working day; a scheduled occurrence on any other day is skipped (hub `spec/jobs.md` section 6). */
public fun interface WorkingDayCalendar {
    public fun isWorkingDay(date: LocalDate): Boolean
}

/** The calendars every implementation has (hub `spec/jobs.md` section 6). */
public object BuiltInCalendars {
    /** Monday to Friday. */
    public const val WORKING_DAYS: String = "workingDays"

    /** Monday to Friday without the public holidays of Czechia. */
    public const val WORKING_DAYS_CZ: String = "workingDays:CZ"

    /** Monday to Friday without the United States federal holidays on their observed days. */
    public const val WORKING_DAYS_US: String = "workingDays:US"

    /** Names that start with it are reserved for this list: an application calendar never does. */
    public const val RESERVED_PREFIX: String = "workingDays"

    public val NAMES: List<String> = listOf(WORKING_DAYS, WORKING_DAYS_CZ, WORKING_DAYS_US)

    private val APPLICATION_NAME = Regex("^[a-z][A-Za-z0-9]*(:[A-Za-z0-9-]+)?$")

    /** Whether an application may register a calendar named [name]: the form of the manifest schema, not reserved. */
    public fun isApplicationName(name: String): Boolean = APPLICATION_NAME.matches(name) && !name.startsWith(RESERVED_PREFIX)
}

/**
 * An application's own calendar, registered as a bean; a job's schedule names it. Its name has the form `<name>` or
 * `<name>:<qualifier>` and never starts with `workingDays`.
 */
public class CalendarRegistration(
    public val name: String,
    public val calendar: WorkingDayCalendar,
) {
    init {
        require(BuiltInCalendars.isApplicationName(name)) {
            "The calendar name \"$name\" is not allowed: use <name> or <name>:<qualifier> (letters, digits, and hyphens in the " +
                "qualifier), not starting with \"${BuiltInCalendars.RESERVED_PREFIX}\" (hub spec/jobs.md section 6)."
        }
    }
}

/** How a tenant's holiday override changes a calendar's day. */
public enum class HolidayKind {
    /** The day is not a working day. */
    ADD,

    /** The day is a working day, although the calendar says otherwise. */
    REMOVE,
}

/**
 * The holiday overrides of tenants (the `Holiday` entity of the jobs module). They apply to the runs of `perTenant` and
 * `boundTenant` jobs in their tenant; `host` jobs use the calendars without them.
 */
public fun interface HolidayOverrides {
    /** The override of [calendar] on [date] in [tenantId], or null when the tenant has none. */
    public fun find(
        tenantId: UUID,
        calendar: String,
        date: LocalDate,
    ): HolidayKind?

    public companion object {
        /** No overrides: what the scheduler uses without the jobs module. */
        public val NONE: HolidayOverrides = HolidayOverrides { _, _, _ -> null }
    }
}
