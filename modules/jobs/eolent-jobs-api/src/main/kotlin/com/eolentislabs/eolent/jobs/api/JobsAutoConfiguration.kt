package com.eolentislabs.eolent.jobs.api

import com.eolentislabs.eolent.data.EolentSchema
import com.eolentislabs.eolent.data.EolentUnitOfWorkAutoConfiguration
import com.eolentislabs.eolent.data.ModuleSchema
import com.eolentislabs.eolent.data.SoftDeletePurger
import com.eolentislabs.eolent.data.SoftDeleteRetention
import com.eolentislabs.eolent.jobs.application.JobEntryService
import com.eolentislabs.eolent.jobs.application.JobService
import com.eolentislabs.eolent.jobs.contracts.JobEntries
import com.eolentislabs.eolent.jobs.infrastructure.JdbcHolidayStore
import com.eolentislabs.eolent.jobs.infrastructure.JdbcJobsStore
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.jobs.CalendarRegistration
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.settings.Settings
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.scheduler.JobScheduler
import com.eolentislabs.eolent.scheduler.JobSchedulerLifecycle
import com.eolentislabs.eolent.scheduler.JobSchedulerOptions
import com.eolentislabs.eolent.scheduler.JobTargets
import com.eolentislabs.eolent.scheduler.WorkingDayCalendars
import com.eolentislabs.eolent.web.RequestTrace
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Clock
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** `eolent.jobs.*`: the scheduler of this instance and the retention of runs. */
@ConfigurationProperties("eolent.jobs")
public data class JobsProperties(
    /** False keeps the operations and stops the scheduler on this instance (a web-only instance). */
    val enabled: Boolean = true,
    /** How often a round looks for due occurrences, runs and stalled attempts. */
    val pollInterval: Duration = Duration.ofSeconds(DEFAULT_POLL_SECONDS),
    /** Ended runs older than this are removed by the host job `Jobs.Runs.Prune`. */
    val runRetention: Duration = Duration.ofDays(DEFAULT_RETENTION_DAYS),
    /** Attempts this instance runs at the same time. */
    val maxConcurrentAttempts: Int = DEFAULT_CONCURRENT_ATTEMPTS,
    /** Entries of queued jobs this instance works on at the same time, a share of its own. */
    val maxConcurrentEntries: Int = DEFAULT_CONCURRENT_ATTEMPTS,
    /** Names this instance in the runs it owns; a random name when not set. */
    val instanceName: String? = null,
) {
    private companion object {
        const val DEFAULT_POLL_SECONDS = 15L
        const val DEFAULT_RETENTION_DAYS = 30L
        const val DEFAULT_CONCURRENT_ATTEMPTS = 16
    }
}

/**
 * The jobs module (hub ADR 0019, `spec/jobs.md`): its tables, Eolent's own scheduler over them, the operations, the
 * holiday overrides, and the host job `Jobs.Runs.Prune`. A module adds a job with a [JobRegistration] bean whose name its
 * manifest declares, and an application its own calendar with a [CalendarRegistration] bean. An attempt runs with the
 * run's trace bound, so its events and audit entries carry the run's `traceparent`.
 */
@AutoConfiguration(after = [EolentUnitOfWorkAutoConfiguration::class])
@EnableConfigurationProperties(JobsProperties::class)
@Import(JobsController::class)
public class JobsAutoConfiguration {
    @Bean
    public fun eolentJobsSchema(): ModuleSchema = ModuleSchema("jobs")

    @Bean
    @ConditionalOnMissingBean
    public fun eolentJobsStore(
        dataSource: DataSource,
        schema: EolentSchema,
        unitOfWork: UnitOfWork,
    ): JdbcJobsStore = JdbcJobsStore(JdbcClient.create(dataSource), schema.vendor, unitOfWork)

    @Bean
    @ConditionalOnMissingBean
    public fun eolentHolidayStore(
        dataSource: DataSource,
        schema: EolentSchema,
        clock: ObjectProvider<Clock>,
    ): JdbcHolidayStore = JdbcHolidayStore(JdbcClient.create(dataSource), schema.vendor, clock.getIfAvailable { Clock.systemUTC() })

    @Bean
    @ConditionalOnMissingBean
    public fun eolentWorkingDayCalendars(
        registrations: ObjectProvider<CalendarRegistration>,
        holidays: JdbcHolidayStore,
    ): WorkingDayCalendars = WorkingDayCalendars(registrations.orderedStream().toList(), holidays)

    /** The host job that removes ended runs after the retention period. */
    @Bean
    public fun eolentJobsRunsPrune(
        store: JdbcJobsStore,
        properties: JobsProperties,
        clock: ObjectProvider<Clock>,
    ): JobRegistration =
        JobRegistration(
            "Jobs.Runs.Prune",
            EolentJob { context ->
                val before = clock.getIfAvailable { Clock.systemUTC() }.instant() - properties.runRetention
                do {
                    context.checkNotCancelled()
                    val removed = store.prune(before, PRUNE_BATCH)
                } while (removed >= PRUNE_BATCH)
            },
        )

    /**
     * The retention of deleted records (hub `spec/soft-delete.md` section 5): the global setting
     * `Jobs.SoftDelete.RetentionDays`, 30 days by default. `0` removes a deleted record at once.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun eolentSoftDeleteRetention(settings: ObjectProvider<Settings>): SoftDeleteRetention =
        SoftDeleteRetention { retentionDays { settings.ifAvailable?.long(RETENTION_SETTING) } }

    /** The host job that removes the deleted records older than the retention period, for good. */
    @Bean
    public fun eolentJobsSoftDeletePurge(purger: ObjectProvider<SoftDeletePurger>): JobRegistration =
        JobRegistration(
            "Jobs.SoftDelete.Purge",
            EolentJob { context ->
                val soft =
                    purger.ifAvailable ?: error("Jobs.SoftDelete.Purge has no SoftDeletePurger bean; deleted records would not be removed.")
                val result = soft.purgeExpired { context.checkNotCancelled() }
                check(result.left == 0) { "${result.left} deleted records could not be purged; ${result.purged} were." }
            },
        )

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList") // What the scheduler needs to know, each optional where the deployment may lack it.
    public fun eolentJobScheduler(
        modules: ModuleSet,
        registrations: ObjectProvider<JobRegistration>,
        store: JdbcJobsStore,
        calendars: WorkingDayCalendars,
        activeTenants: ObjectProvider<ActiveTenantList>,
        boundTenants: ObjectProvider<BoundTenantProvider>,
        directory: ObjectProvider<TenantDirectory>,
        tenancy: ObjectProvider<TenancyOptions>,
        properties: JobsProperties,
        clock: ObjectProvider<Clock>,
    ): JobScheduler =
        JobScheduler(
            modules.manifests,
            registrations.orderedStream().toList(),
            store,
            calendars,
            JobTargets(activeTenants.ifAvailable, boundTenants.ifAvailable, directory.ifAvailable, tenancy.ifAvailable?.builtInTenantId),
            clock.getIfAvailable { Clock.systemUTC() },
            JobSchedulerOptions(
                pollInterval = properties.pollInterval,
                maxConcurrentAttempts = properties.maxConcurrentAttempts,
                maxConcurrentEntries = properties.maxConcurrentEntries,
                owner = properties.instanceName ?: ("instance-" + UUID.randomUUID()),
            ),
            attemptScope = { run, block -> run.traceparent?.let { RequestTrace.run(TraceContext(it)) { block() } } ?: block() },
        )

    @Bean
    @ConditionalOnProperty(prefix = "eolent.jobs", name = ["enabled"], havingValue = "true", matchIfMissing = true)
    public fun eolentJobSchedulerLifecycle(
        scheduler: JobScheduler,
        properties: JobsProperties,
    ): JobSchedulerLifecycle = JobSchedulerLifecycle(scheduler, properties.pollInterval)

    @Bean
    @ConditionalOnMissingBean
    @Suppress("LongParameterList")
    public fun eolentJobService(
        scheduler: JobScheduler,
        store: JdbcJobsStore,
        holidays: JdbcHolidayStore,
        calendars: WorkingDayCalendars,
        unitOfWork: UnitOfWork,
        audit: ObjectProvider<AuditTrail>,
        access: AccessEvaluator,
        clock: ObjectProvider<Clock>,
    ): JobService =
        JobService(
            scheduler,
            store,
            holidays,
            calendars,
            unitOfWork,
            audit.ifAvailable,
            access,
            clock.getIfAvailable {
                Clock.systemUTC()
            },
        )

    /** How a module's code adds entries to its queued jobs, inside its unit of work. */
    @Bean
    @ConditionalOnMissingBean(JobEntries::class)
    public fun eolentJobEntries(
        modules: ModuleSet,
        store: JdbcJobsStore,
        boundTenants: ObjectProvider<BoundTenantProvider>,
        tenancy: ObjectProvider<TenancyOptions>,
        clock: ObjectProvider<Clock>,
    ): JobEntryService =
        JobEntryService(
            modules.manifests,
            store,
            boundTenants.ifAvailable,
            tenancy.ifAvailable?.builtInTenantId,
            clock.getIfAvailable { Clock.systemUTC() },
        )

    private companion object {
        const val PRUNE_BATCH = 500
        const val RETENTION_SETTING = "Jobs.SoftDelete.RetentionDays"
    }
}

/** The retention period of deleted records in days: the setting, never below 0 (purge at once), 30 when no setting says. */
internal fun retentionDays(read: () -> Long?): Long = read()?.coerceAtLeast(0) ?: SoftDeleteRetention.DEFAULT_DAYS
