package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.jobs.CalendarRegistration
import com.eolentislabs.eolent.kernel.jobs.WorkingDayCalendar
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class JobScheduleChecksTest {
    private fun module(vararg schedules: ManifestJob.Schedule?) =
        ModuleManifest(
            manifestVersion = "0.2",
            name = "rates",
            version = SemanticVersion.parse("1.0.0"),
            jobs =
                schedules.mapIndexed {
                    index,
                    schedule,
                    ->
                    ManifestJob("Rates.Job$index", ManifestJob.Tenancy.HOST, schedule = schedule)
                },
        )

    @Test
    fun `schedules that can run pass, with built-in and registered calendars`() {
        val calendars = WorkingDayCalendars(listOf(CalendarRegistration("company", WorkingDayCalendar { true })))
        val manifest =
            module(
                null,
                ManifestJob.Schedule("45 14 * * *", "Europe/Prague", "workingDays:US"),
                ManifestJob.Schedule("0 6 * * MON", "UTC", "company"),
            )
        assertThat(JobScheduleChecks.problems(listOf(manifest), calendars)).isEmpty()
    }

    @Test
    fun `an unreadable cron and an unregistered calendar fail the start, all at once`() {
        val manifest = module(ManifestJob.Schedule("0 25 * * *"), ManifestJob.Schedule("0 6 * * *", "UTC", "company"))
        assertThat(JobScheduleChecks.problems(listOf(manifest), WorkingDayCalendars())).hasSize(2)
        assertThatThrownBy { JobScheduleChecks.check(listOf(manifest), WorkingDayCalendars()) }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("Rates.Job0")
            .hasMessageContaining("\"company\"")
    }
}
