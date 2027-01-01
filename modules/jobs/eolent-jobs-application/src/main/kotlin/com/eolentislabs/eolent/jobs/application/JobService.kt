package com.eolentislabs.eolent.jobs.application

import com.eolentislabs.eolent.jobs.contracts.JobStarter
import com.eolentislabs.eolent.jobs.domain.Holiday
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.jobs.HolidayKind
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStarter
import com.eolentislabs.eolent.scheduler.JobRunStatus
import com.eolentislabs.eolent.scheduler.JobRuns
import com.eolentislabs.eolent.scheduler.JobScheduler
import com.eolentislabs.eolent.scheduler.WorkingDayCalendars
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.util.UUID

/** A job as the operations show it (hub `spec/jobs.md` section 5). */
public data class JobView(
    val job: ManifestJob,
    val paused: Boolean,
    val nextOccurrenceAt: Instant?,
    /** Whether the caller may start it: it is not queued, has a run permission and the caller holds it. */
    val canBeStarted: Boolean,
    /** For a queued job, whether the caller may run its failed entries again: the caller holds its run permission. */
    val canRetry: Boolean = false,
)

/** The input of a holiday override; a missing property is null and reported by the validation. */
public data class NewHoliday(
    val date: String?,
    val calendar: String?,
    val kind: String?,
)

/**
 * The operations of the jobs module. [host] chooses the host operations (`host` jobs, no tenant) or the tenant ones
 * (`perTenant` jobs, and `boundTenant` jobs in their bound tenant, in the current tenant). A job the operations do not
 * show is `404`, like one that does not exist.
 */
@Suppress("TooManyFunctions", "LongParameterList") // One method per operation of the manifest.
public class JobService(
    private val scheduler: JobScheduler,
    private val store: JobsStore,
    private val holidays: HolidayStore,
    private val calendars: WorkingDayCalendars,
    private val unitOfWork: UnitOfWork,
    private val audit: AuditTrail?,
    private val access: AccessEvaluator,
    private val clock: Clock,
) : JobStarter {
    /** The jobs of the current tenant, or the host jobs, by name. */
    public fun jobs(host: Boolean): List<JobView> {
        val tenantId = tenantOf(host)
        val states = store.schedules(JobRuns.tenantKey(tenantId)).associateBy { it.job }
        val now = clock.instant()
        return visible(host, tenantId).map { job ->
            val paused = states[job.name]?.paused == true
            val holds = holdsRunPermission(job, tenantId)
            val next = if (paused) null else scheduler.nextOccurrence(job.name, now, tenantId)
            JobView(job, paused, next, holds && !job.queue, holds && job.queue)
        }
    }

    /** Starts a run of [name] now; [key] is the request's `Idempotency-Key`, which a tenant job requires and a host job does not take. */
    public fun run(
        name: String,
        host: Boolean,
        key: String?,
    ): JobRunRecord {
        val tenantId = tenantOf(host)
        val job = find(name, host, tenantId)
        if (key == null && !host) throw ValidationException.of(PlatformErrors.Items.REQUIRED, ProblemLocation.Parameter("Idempotency-Key"))
        requireRunPermission(job, tenantId)
        if (job.queue) throw queuedJob(job.name)
        val caller = TenantContext.currentCaller
        val starter = caller?.let { JobRunStarter(actorType(it), it.id) }
        return insert(job, tenantId, JobTrigger.MANUAL, starter) { outbox ->
            audit?.recordAction(outbox, MODULE, scheduleEntity(host), name, "run")
        }
    }

    override fun start(job: String): UUID {
        val manifest = requireNotNull(scheduler.jobs[job]) { "No installed module declares the job \"$job\"." }
        val host = manifest.tenancy == ManifestJob.Tenancy.HOST
        val tenantId = TenantContext.currentTenantId
        require(host == (tenantId == null)) {
            "The job \"$job\" is ${manifest.tenancy.wireName}; start it ${if (host) "without" else "in"} a tenant."
        }
        if (manifest.queue) throw queuedJob(manifest.name)
        // A load of old data queues no run (hub spec/load.md section 6).
        if (LoadScope.isActive) return UUID.randomUUID()
        return insert(manifest, tenantId, JobTrigger.CODE, null) {}.id
    }

    /**
     * Runs one failed entry of a queued job again: the same id and key, with a new set of attempts. It needs the job's
     * run permission; anything that is not a failed entry is `409 Jobs.Runs.NotFailed`. Audited as the caller's action.
     */
    public fun retry(id: UUID): JobRunRecord {
        val run = getRun(id, host = false) ?: throw NotFoundException()
        val tenantId = TenantContext.requireTenantId()
        val job = find(run.job, host = false, tenantId)
        if (job.runPermission != null) requireRunPermission(job, tenantId)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        unitOfWork.run { outbox ->
            if (!job.queue || !store.requeue(id, JobRuns.tenantKey(tenantId), now)) {
                throw ModuleException(NOT_FAILED, "Only a failed entry of a queued job can be run again.")
            }
            audit?.recordAction(outbox, MODULE, scheduleEntity(false), job.name, "retry")
        }
        return run.copy(
            status = JobRunStatus.QUEUED,
            attempt = 1,
            nextAttemptAt = now,
            startedAt = null,
            finishedAt = null,
            error = null,
            traceparent = null,
        )
    }

    /**
     * Runs again every entry of the queued job [name] that had failed when the call began, in transactions of bounded
     * size, and returns how many this call queued. A job that is not queued is `404`. Audited once.
     */
    public fun retryFailed(name: String): Int {
        val tenantId = TenantContext.requireTenantId()
        val job = find(name, host = false, tenantId)
        if (!job.queue) throw NotFoundException()
        requireRunPermission(job, tenantId)
        val began = clock.instant().truncatedTo(ChronoUnit.MICROS)
        var count = 0
        var first = true
        do {
            val audited = first
            val moved =
                unitOfWork.run { outbox ->
                    val rows = store.requeueFailed(job.name, JobRuns.tenantKey(tenantId), began, clock.instant(), RETRY_BATCH)
                    if (audited) audit?.recordAction(outbox, MODULE, scheduleEntity(false), job.name, "retry-failed")
                    rows
                }
            first = false
            count += moved
        } while (moved > 0)
        return count
    }

    /** Pauses or resumes the schedule of [name] in the current tenant, or of a host job. */
    public fun setPaused(
        name: String,
        host: Boolean,
        paused: Boolean,
    ): JobView {
        val tenantId = tenantOf(host)
        val job = find(name, host, tenantId)
        val key = JobRuns.tenantKey(tenantId)
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        unitOfWork.run { outbox ->
            if (store.schedule(name, key) == null) store.createSchedule(name, key, now)
            store.setPaused(name, key, paused, now)
            audit?.recordAction(outbox, MODULE, scheduleEntity(host), name, if (paused) "pause" else "resume")
        }
        return jobs(host).single { it.job.name == job.name }
    }

    /** A run of the current tenant, or a host run; null when there is none the caller may see. */
    public fun getRun(
        id: UUID,
        host: Boolean,
    ): JobRunRecord? {
        val tenantId = tenantOf(host)
        val names = visible(host, tenantId).map { it.name }.toSet()
        return store.get(id, JobRuns.tenantKey(tenantId))?.takeIf { it.job in names }
    }

    /** The runs of the current tenant, or the host runs, newest first. */
    public fun runs(
        host: Boolean,
        filter: RunFilter,
        limit: Int,
        after: RunPosition?,
    ): RunPage {
        val tenantId = tenantOf(host)
        val names = visible(host, tenantId).map { it.name }.toSet()
        // Only the jobs the operations show: a host job's runs never reach a tenant list, whatever the filter says.
        val jobs = if (filter.jobs.isEmpty()) names else filter.jobs.intersect(names)
        if (jobs.isEmpty()) return RunPage(emptyList(), false)
        return store.list(JobRuns.tenantKey(tenantId), filter.copy(jobs = jobs), limit, after)
    }

    /** The holiday overrides of the current tenant, by date. */
    public fun holidays(): List<Holiday> {
        TenantContext.requireTenantId()
        return holidays.list()
    }

    /** Adds a holiday override in the current tenant; `400` for an invalid one, also for a second override of the same day. */
    public fun addHoliday(input: NewHoliday): Holiday {
        val tenantId = TenantContext.requireTenantId()
        val (date, kind) = validate(input)
        val holiday =
            Holiday(
                UUID.randomUUID(),
                tenantId,
                checkNotNull(date),
                checkNotNull(input.calendar),
                checkNotNull(kind),
                clock.instant().truncatedTo(ChronoUnit.MICROS),
            )
        try {
            unitOfWork.run { outbox ->
                holidays.add(holiday)
                audit?.recordChange(
                    outbox,
                    MODULE,
                    HOLIDAY,
                    AuditKind.CREATE,
                    holiday.id.toString(),
                    AuditChanges.between(null, shown(holiday)),
                )
            }
        } catch (_: UniqueViolationException) {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/date"))
        }
        holidays.changed(tenantId)
        return holiday
    }

    /** Removes a holiday override of the current tenant; `404` when there is none. */
    public fun removeHoliday(id: UUID) {
        val tenantId = TenantContext.requireTenantId()
        unitOfWork.run { outbox ->
            val holiday = holidays.get(id) ?: throw NotFoundException()
            holidays.remove(id)
            audit?.recordChange(outbox, MODULE, HOLIDAY, AuditKind.DELETE, id.toString(), AuditChanges.between(shown(holiday), null))
        }
        holidays.changed(tenantId)
    }

    // Every problem of the input at once; the parsed date and kind when there is none.
    private fun validate(input: NewHoliday): Pair<LocalDate, HolidayKind> {
        val problems = mutableListOf<ValidationItem>()

        fun problem(
            code: ErrorCode,
            pointer: String,
        ) {
            problems += ValidationItem(code, ProblemLocation.Pointer(pointer))
        }
        val date = input.date?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        when {
            input.date == null -> problem(PlatformErrors.Items.REQUIRED, "/date")
            date == null -> problem(PlatformErrors.Items.INVALID, "/date")
        }
        when {
            input.calendar == null -> problem(PlatformErrors.Items.REQUIRED, "/calendar")
            !calendars.isKnown(input.calendar) -> problem(PlatformErrors.Items.UNKNOWN_VALUE, "/calendar")
        }
        val kind = input.kind?.let { k -> HolidayKind.entries.firstOrNull { it.name.lowercase() == k } }
        when {
            input.kind == null -> problem(PlatformErrors.Items.REQUIRED, "/kind")
            kind == null -> problem(PlatformErrors.Items.UNKNOWN_VALUE, "/kind")
        }
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return checkNotNull(date) to checkNotNull(kind)
    }

    private fun insert(
        job: ManifestJob,
        tenantId: UUID?,
        trigger: JobTrigger,
        starter: JobRunStarter?,
        record: (com.eolentislabs.eolent.kernel.outbox.Outbox) -> Unit,
    ): JobRunRecord {
        val now = clock.instant().truncatedTo(ChronoUnit.MICROS)
        val run = checkNotNull(scheduler.newRun(job.name, tenantId, trigger, starter, now))
        var inserted = false
        try {
            unitOfWork.run { outbox ->
                inserted = false
                store.insertInTransaction(run)
                inserted = true
                record(outbox)
            }
        } catch (violation: UniqueViolationException) {
            // The run and the lock are inserted together: a violation of either (a second start at the same instant hits
            // the run's key) means a run of the job is in progress for this target. One after them is not, and stays.
            if (inserted) throw violation
            throw ModuleException(ALREADY_RUNNING, "The job has a run in progress.", mapOf("job" to job.name))
        }
        return run
    }

    private fun visible(
        host: Boolean,
        tenantId: UUID?,
    ): List<ManifestJob> =
        scheduler.jobs.values
            .filter { job ->
                when (job.tenancy) {
                    ManifestJob.Tenancy.HOST -> host
                    ManifestJob.Tenancy.PER_TENANT -> !host
                    ManifestJob.Tenancy.BOUND_TENANT -> !host && scheduler.boundTenantOf(job.name) == tenantId
                }
            }.sortedBy { it.name }

    private fun find(
        name: String,
        host: Boolean,
        tenantId: UUID?,
    ): ManifestJob = visible(host, tenantId).firstOrNull { it.name == name } ?: throw NotFoundException()

    private fun queuedJob(name: String) =
        ModuleException(QUEUED_JOB, "A queued job works through its entries and cannot be started by hand.", mapOf("job" to name))

    private fun requireRunPermission(
        job: ManifestJob,
        tenantId: UUID?,
    ) {
        if (!holdsRunPermission(job, tenantId)) throw PlatformException(PlatformErrors.FORBIDDEN)
    }

    private fun holdsRunPermission(
        job: ManifestJob,
        tenantId: UUID?,
    ): Boolean {
        val permission = job.runPermission ?: return false
        val caller = TenantContext.currentCaller ?: return false
        return access.holds(caller, tenantId, PermissionName(permission))
    }

    private fun tenantOf(host: Boolean): UUID? = if (host) null else TenantContext.requireTenantId()

    private fun scheduleEntity(host: Boolean) = if (host) "HostJobSchedule" else "JobSchedule"

    private fun actorType(caller: Caller): String = if (caller.kind == PrincipalKind.AGENT) "agent" else "user"

    private fun shown(holiday: Holiday): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("date", holiday.date.toString())
            .put("calendar", holiday.calendar)
            .put("kind", holiday.kind.name.lowercase())

    public companion object {
        public const val MODULE: String = "jobs"
        public const val HOLIDAY: String = "Holiday"

        /** `409`: the job has a run in progress for this tenant (or the host). */
        public val ALREADY_RUNNING: ErrorType = ErrorType(ErrorCode.module("Jobs", "Runs", "AlreadyRunning"), 409)

        /** `409`: a queued job is not started by hand. */
        public val QUEUED_JOB: ErrorType = ErrorType(ErrorCode.module("Jobs", "Runs", "QueuedJob"), 409)

        /** `409`: what is to be run again is not a failed entry. */
        public val NOT_FAILED: ErrorType = ErrorType(ErrorCode.module("Jobs", "Runs", "NotFailed"), 409)

        // How many failed entries one transaction moves back into the queue.
        private const val RETRY_BATCH = 500
    }
}
