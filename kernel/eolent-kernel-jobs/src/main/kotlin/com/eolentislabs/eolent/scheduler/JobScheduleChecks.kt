package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.manifest.ModuleManifest

/**
 * The checks of the jobs' schedules that need the application, made at startup (hub `spec/jobs.md` sections 2 and 6): every
 * cron expression is read in full, and every calendar a schedule names is built in or registered, so a wrong schedule
 * fails the start, not the first occurrence.
 */
public object JobScheduleChecks {
    /** Every problem of the jobs of [manifests]; empty when all can be scheduled. */
    public fun problems(
        manifests: List<ModuleManifest>,
        calendars: WorkingDayCalendars,
    ): List<String> =
        manifests
            .flatMap { manifest ->
                manifest.jobs.mapNotNull { job -> job.schedule?.let { "module \"${manifest.name}\", job \"${job.name}\"" to it } }
            }.flatMap { (what, schedule) ->
                listOfNotNull(
                    runCatching { JobSchedule.parse(schedule.cron, schedule.timeZone) }.exceptionOrNull()?.let { "$what: ${it.message}" },
                    schedule.calendar?.takeUnless(calendars::isKnown)?.let {
                        "$what: the calendar \"$it\" is neither built in nor registered by the application " +
                            "(known: ${calendars.names.joinToString()})"
                    },
                )
            }

    /** Throws [IllegalStateException] listing every problem of [problems]. */
    public fun check(
        manifests: List<ModuleManifest>,
        calendars: WorkingDayCalendars,
    ) {
        val problems = problems(manifests, calendars)
        check(problems.isEmpty()) { "The jobs cannot be scheduled:\n" + problems.joinToString("\n") { "  - $it" } }
    }
}
