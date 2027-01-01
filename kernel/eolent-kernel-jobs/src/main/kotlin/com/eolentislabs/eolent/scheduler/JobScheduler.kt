package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.jobs.EolentJob
import com.eolentislabs.eolent.kernel.jobs.JobContext
import com.eolentislabs.eolent.kernel.jobs.JobRegistration
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.manifest.ManifestJob
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val DEFAULT_POLL_SECONDS = 15L
private const val DEFAULT_MAX_HEARTBEAT_SECONDS = 30L
private const val DEFAULT_LATE_MINUTES = 5L
private const val DEFAULT_BATCH_SIZE = 50
private const val DEFAULT_CONCURRENT_ATTEMPTS = 16
private const val DEFAULT_CONCURRENT_ENTRIES = 16

/** Settings of the scheduler. */
public data class JobSchedulerOptions(
    /** How often a round looks for due occurrences, runs and stalled attempts. */
    val pollInterval: Duration = Duration.ofSeconds(DEFAULT_POLL_SECONDS),
    /** The longest wait between two heartbeats of an attempt; a shorter one applies to a short timeout (a third of it). */
    val maxHeartbeatInterval: Duration = Duration.ofSeconds(DEFAULT_MAX_HEARTBEAT_SECONDS),
    /** With `missedRuns: skip`, an occurrence older than this when it is found is a missed run, not one on time. */
    val lateTolerance: Duration = Duration.ofMinutes(DEFAULT_LATE_MINUTES),
    /** How many runs one round starts, and how many stalled runs it reads. */
    val batchSize: Int = DEFAULT_BATCH_SIZE,
    /** Attempts this instance runs at the same time. */
    val maxConcurrentAttempts: Int = DEFAULT_CONCURRENT_ATTEMPTS,
    /**
     * Entries of queued jobs this instance works on at the same time. A share of its own, so waiting entries never keep
     * scheduled and manual runs from starting (hub `spec/jobs.md` section 9).
     */
    val maxConcurrentEntries: Int = DEFAULT_CONCURRENT_ENTRIES,
    /** Names this instance in the runs it owns. */
    val owner: String = "instance-" + UUID.randomUUID(),
)

/** Where the scheduler finds the tenants its `perTenant` and `boundTenant` jobs run in. */
public class JobTargets(
    public val activeTenants: ActiveTenantList? = null,
    public val boundTenants: BoundTenantProvider? = null,
    /** Checked for a bound tenant's status: a suspended tenant gets no scheduled run. */
    public val directory: TenantDirectory? = null,
    /** The built-in tenant of a `single` deployment: every tenant job runs there. */
    public val builtInTenantId: UUID? = null,
)

/**
 * Eolent's own scheduler (hub ADR 0019, `spec/jobs.md` sections 3 and 4). A round, which the application runs every
 * [JobSchedulerOptions.pollInterval] on each instance:
 * 1. for each scheduled job and target, decides the latest due occurrence since the target's cursor (calendar, pause and
 *    missed runs) and claims it by inserting its run under the unique key (job, tenant key, occurrence); a run of the
 *    job in progress for that target makes it `skipped`;
 * 2. takes over attempts whose heartbeat is older than their job's timeout (their instance stopped);
 * 3. starts due runs by a conditional update, each attempt on its own thread, in the run's tenant, with the `system`
 *    actor naming the job and the run;
 * 4. starts due entries of queued jobs in a share of their own, the tenants with waiting entries taking turns.
 *
 * [supervise], which the application calls about every second, writes the heartbeats of this instance's attempts and
 * cancels those past their timeout or taken over.
 */
@Suppress("TooManyFunctions") // Rounds, supervision and attempts share the in-flight attempts; splitting would scatter them.
public class JobScheduler(
    manifests: List<ModuleManifest>,
    registrations: List<JobRegistration>,
    private val store: JobRunStore,
    private val calendars: WorkingDayCalendars,
    private val targets: JobTargets,
    private val clock: Clock = Clock.systemUTC(),
    private val options: JobSchedulerOptions = JobSchedulerOptions(),
    private val executor: Executor = Executors.newVirtualThreadPerTaskExecutor(),
    /** Wraps each attempt, inside its tenant and component: the application binds its trace there. */
    private val attemptScope: (JobRunRecord, () -> Unit) -> Unit = { _, block -> block() },
) {
    private class Definition(
        val module: String,
        val manifest: ManifestJob,
        val schedule: JobSchedule?,
        val code: EolentJob,
    )

    private class Attempt(
        val run: JobRunRecord,
        val deadline: Instant,
        val heartbeatInterval: Duration,
    ) {
        val cancelled = AtomicBoolean()
        val timedOut = AtomicBoolean()

        @Volatile var thread: Thread? = null

        @Volatile var lastHeartbeat: Instant = run.heartbeatAt ?: Instant.MIN

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) thread?.interrupt()
        }
    }

    private val logger: System.Logger = System.getLogger(JobScheduler::class.java.name)
    private val definitions: Map<String, Definition>
    private val attempts = ConcurrentHashMap<UUID, Attempt>()
    private val queueJobs: List<String>
    private val work = Semaphore(0)

    // The tenant whose entry was started last: the next round begins with the one after it.
    private var lastTenant: UUID? = null

    // The last round may have left entries waiting, so an entry that ends starts the next round at once.
    @Volatile private var entriesWaiting = false

    init {
        JobScheduleChecks.check(manifests, calendars)
        val code = registrations.groupBy { it.name }
        code
            .filterValues { it.size > 1 }
            .keys
            .firstOrNull()
            ?.let { error("The job \"$it\" has more than one registration.") }
        val declared = manifests.flatMap { manifest -> manifest.jobs.map { manifest.name to it } }
        val problems = mutableListOf<String>()
        declared.filter { it.second.name !in code }.forEach {
            problems +=
                "job \"${it.second.name}\" of module \"${it.first}\" has no registration"
        }
        val names = declared.map { it.second.name }.toSet()
        code.keys.filter { it !in names }.forEach { problems += "the registration \"$it\" names no job of an installed module's manifest" }
        for ((module, job) in declared) {
            if (job.timeout < MIN_TIMEOUT) {
                problems +=
                    "job \"${job.name}\" has a timeout of ${job.timeout}; at least $MIN_TIMEOUT, so its heartbeats keep a healthy attempt"
            }
            if (job.tenancy == ManifestJob.Tenancy.PER_TENANT && targets.activeTenants == null && targets.builtInTenantId == null) {
                problems += "job \"${job.name}\" is perTenant, but nothing lists the active tenants (install the tenants module)"
            }
            if (job.tenancy == ManifestJob.Tenancy.BOUND_TENANT && targets.boundTenants?.boundTenant(module) == null &&
                targets.builtInTenantId == null
            ) {
                problems += "job \"${job.name}\" of module \"$module\" is boundTenant, but the deployment binds no tenant"
            }
        }
        check(problems.isEmpty()) { "The jobs cannot be scheduled:\n" + problems.joinToString("\n") { "  - $it" } }
        definitions =
            declared.associate { (module, job) ->
                job.name to
                    Definition(
                        module,
                        job,
                        job.schedule?.let { JobSchedule.parse(it.cron, it.timeZone) },
                        code.getValue(job.name).single().job,
                    )
            }
        queueJobs = declared.filter { it.second.queue }.map { it.second.name }
    }

    /** The jobs this scheduler knows, by name. */
    public val jobs: Map<String, ManifestJob> get() = definitions.mapValues { it.value.manifest }

    /** The module that declares [job], or null. */
    public fun moduleOf(job: String): String? = definitions[job]?.module

    /**
     * Waits for the next round: [timeout], or less when an entry ended and others may be waiting for its place.
     */
    public fun awaitWork(timeout: Duration) {
        if (work.tryAcquire(timeout.toNanos(), TimeUnit.NANOSECONDS)) work.drainPermits()
    }

    /** The tenant a `boundTenant` job runs in, or null when the deployment binds none (or the job is not one). */
    public fun boundTenantOf(job: String): UUID? {
        val definition = definitions[job]?.takeIf { it.manifest.tenancy == ManifestJob.Tenancy.BOUND_TENANT } ?: return null
        return targets.boundTenants?.boundTenant(definition.module) ?: targets.builtInTenantId
    }

    /** How many attempts this instance is running. */
    public val attemptsInFlight: Int get() = attempts.size

    /** The next occurrence of [job] after [after] for [tenantId] (calendar and overrides applied), or null. */
    public fun nextOccurrence(
        job: String,
        after: Instant,
        tenantId: UUID? = null,
    ): Instant? {
        val definition = definitions[job] ?: return null
        val schedule = definition.schedule ?: return null
        val calendar = definition.manifest.schedule?.calendar
        return schedule.between(after, after + JobSchedule.MAX_LOOK_BACK).firstOrNull {
            calendar == null || calendars.isWorkingDay(calendar, schedule.localDate(it), tenantId)
        }
    }

    /**
     * A new `queued` run of [job] for [tenantId] started by a person or by code at [now]; the jobs module claims it with
     * [JobRunStore.claim] (a `BUSY` result is `409 Jobs.Runs.AlreadyRunning`). Null when the job is unknown.
     */
    public fun newRun(
        job: String,
        tenantId: UUID?,
        trigger: JobTrigger,
        startedBy: JobRunStarter?,
        now: Instant,
        traceparent: String? = null,
    ): JobRunRecord? {
        val definition = definitions[job] ?: return null
        return JobRunRecord(
            id = UUID.randomUUID(),
            job = job,
            tenantId = tenantId,
            scheduledAt = now,
            trigger = trigger,
            status = JobRunStatus.QUEUED,
            attempt = 1,
            maxAttempts = definition.manifest.retry.maxAttempts,
            startedBy = startedBy,
            traceparent = traceparent ?: TraceContext.newTrace().traceparent,
        )
    }

    /** One round. Runs outside any tenant or caller scope, like the outbox dispatcher. */
    public fun round() {
        check(TenantContext.currentTenantId == null && TenantContext.currentCaller == null) {
            "The scheduler runs as system work, outside any tenant or caller scope; start its rounds from a scheduler thread."
        }
        val now = clock.instant()
        for (definition in definitions.values) {
            if (definition.schedule == null) continue
            for (tenantId in targetsOf(definition)) {
                guarded("scheduling ${definition.manifest.name}") { decide(definition, tenantId, now) }
            }
        }
        guarded("taking over stalled attempts") { takeOver(now) }
        guarded("starting due runs") { startDue(now) }
        guarded("starting entries") { startEntries(now) }
    }

    /** Writes the heartbeats of this instance's attempts and cancels those past their deadline or taken over. */
    public fun supervise() {
        val now = clock.instant()
        for (attempt in attempts.values.filterNot { it.cancelled.get() }) {
            if (now >= attempt.deadline) {
                attempt.timedOut.set(true)
                attempt.cancel()
            } else if (Duration.between(attempt.lastHeartbeat, now) >= attempt.heartbeatInterval) {
                heartbeat(attempt, now)
            }
        }
    }

    private fun heartbeat(
        attempt: Attempt,
        now: Instant,
    ) {
        // A refused heartbeat means another instance took the attempt over; a failing store is tried again next time.
        when (guarded("the heartbeat of run ${attempt.run.id}") { store.heartbeat(attempt.run, options.owner, now) }) {
            false -> attempt.cancel()
            true -> attempt.lastHeartbeat = now
            null -> Unit
        }
    }

    // perTenant: every active tenant; boundTenant: the module's bound tenant if it is active; host: none (null).
    private fun targetsOf(definition: Definition): List<UUID?> =
        when (definition.manifest.tenancy) {
            ManifestJob.Tenancy.HOST -> {
                listOf(null)
            }

            ManifestJob.Tenancy.PER_TENANT -> {
                targets.activeTenants?.listActive() ?: listOfNotNull(targets.builtInTenantId)
            }

            ManifestJob.Tenancy.BOUND_TENANT -> {
                val bound = targets.boundTenants?.boundTenant(definition.module) ?: targets.builtInTenantId
                listOfNotNull(bound?.takeIf { isActive(it) })
            }
        }

    // Without a directory (a deployment with no tenants module) the bound tenant is taken as active; a tenant the
    // directory does not know, like a suspended one, gets no scheduled run.
    private fun isActive(tenantId: UUID): Boolean {
        val directory = targets.directory ?: return true
        return directory.findById(tenantId)?.status == TenantStatus.ACTIVE
    }

    private fun decide(
        definition: Definition,
        tenantId: UUID?,
        now: Instant,
    ) {
        val job = definition.manifest
        val key = JobRuns.tenantKey(tenantId)
        val state = store.schedule(job.name, key) ?: store.createSchedule(job.name, key, now)
        if (state.paused) return
        val from = maxOf(state.cursor ?: state.knownSince, state.knownSince)
        val calendar = job.schedule?.calendar
        val schedule = definition.schedule ?: return
        val latest =
            schedule.latestBetween(from, now) { date -> calendar == null || calendars.isWorkingDay(calendar, date, tenantId) } ?: return
        if (job.missedRuns == ManifestJob.MissedRuns.SKIP && Duration.between(latest, now) > options.lateTolerance) {
            store.moveCursor(job.name, key, state.cursor, latest)
            return
        }
        val run =
            JobRunRecord(
                id = UUID.randomUUID(),
                job = job.name,
                tenantId = tenantId,
                scheduledAt = latest,
                trigger = JobTrigger.SCHEDULE,
                status = JobRunStatus.QUEUED,
                attempt = 1,
                maxAttempts = job.retry.maxAttempts,
                traceparent = TraceContext.newTrace().traceparent,
            )
        if (store.claim(run) == ClaimResult.BUSY) {
            store.recordSkipped(run.copy(status = JobRunStatus.SKIPPED, finishedAt = now))
        }
        store.moveCursor(job.name, key, state.cursor, latest)
    }

    // Each job's stalled runs by its own timeout, so the runs of one job never use up another job's batch.
    private fun takeOver(now: Instant) {
        for (definition in definitions.values) {
            val timeout = definition.manifest.timeout
            for (run in store.stalled(definition.manifest.name, now - timeout, options.batchSize)) {
                if (attempts.containsKey(run.id)) continue
                val error = "The instance running the attempt stopped."
                if (store.finish(run, failed(definition, run, error, now), now)) {
                    logger.log(System.Logger.Level.WARNING, "Took over attempt ${run.attempt} of run ${run.id} (${run.job}): $error")
                }
            }
        }
    }

    private fun startDue(now: Instant) {
        val free = options.maxConcurrentAttempts - (attempts.size - entriesInFlight())
        if (free <= 0) return
        for (run in store.due(now, minOf(free, options.batchSize)).filter { it.job in definitions }) {
            store.start(run, options.owner, now)?.let { launch(definitions.getValue(run.job), it, now) }
        }
    }

    // Entries have a share of their own, and the tenants with waiting entries take turns: the round starts with the tenant
    // after the last one served, one entry each until the share is full (hub spec/jobs.md section 9, fairness).
    private fun startEntries(now: Instant) {
        var free = options.maxConcurrentEntries - entriesInFlight()
        if (queueJobs.isEmpty() || free <= 0) return
        val waiting = store.dueEntryTenants(now, queueJobs)
        if (waiting.isEmpty()) {
            entriesWaiting = false
            return
        }
        // Entries of a suspended tenant wait.
        val active = queueJobs.flatMap { targetsOf(definitions.getValue(it)) }.filterNotNull().toSet()
        val tenants = waiting.filter { it in active }.sorted()
        val last = lastTenant
        val after = if (last == null) 0 else tenants.indexOfFirst { it > last }.coerceAtLeast(0)
        val turns = ArrayDeque<Pair<UUID, ArrayDeque<JobRunRecord>>>()
        for (tenant in (tenants.drop(after) + tenants.take(after)).take(free)) {
            turns.add(tenant to ArrayDeque(store.dueEntries(tenant, now, queueJobs, free)))
        }
        var lost = false
        while (free > 0 && turns.isNotEmpty()) {
            val (tenant, entries) = turns.removeFirst()
            val entry = entries.removeFirstOrNull()
            if (entry != null) {
                if (startEntry(entry, now)) {
                    free--
                    lastTenant = tenant
                } else {
                    lost = true
                }
                turns.add(tenant to entries)
            }
        }
        entriesWaiting = free == 0 || lost
    }

    // False when another instance was first.
    private fun startEntry(
        entry: JobRunRecord,
        now: Instant,
    ): Boolean {
        val started = store.start(entry, options.owner, now) ?: return false
        // Before the launch: an entry that ends at once must see that others may be waiting.
        entriesWaiting = true
        launch(definitions.getValue(started.job), started, now)
        return true
    }

    private fun entriesInFlight(): Int = attempts.values.count { it.run.trigger == JobTrigger.QUEUE }

    private fun launch(
        definition: Definition,
        run: JobRunRecord,
        now: Instant,
    ) {
        val timeout = definition.manifest.timeout
        val interval = minOf(options.maxHeartbeatInterval, timeout.dividedBy(HEARTBEATS_PER_TIMEOUT))
        val attempt = Attempt(run, now + timeout, interval).also { it.lastHeartbeat = now }
        attempts[run.id] = attempt
        try {
            executor.execute { execute(definition, attempt) }
        } catch (
            @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
        ) {
            attempts.remove(run.id)
            store.finish(run, failed(definition, run, JobRuns.summary(exception), now), now)
        }
    }

    // Any failure of the job's code fails the attempt; nothing it throws escapes into the executor.
    @Suppress("TooGenericExceptionCaught")
    private fun execute(
        definition: Definition,
        attempt: Attempt,
    ) {
        val run = attempt.run
        attempt.thread = Thread.currentThread()
        val outcome =
            try {
                val context =
                    JobContext(
                        run.job,
                        run.id,
                        run.tenantId,
                        run.scheduledAt,
                        run.trigger,
                        run.attempt,
                        attempt.deadline,
                        run.key,
                    ) { attempt.cancelled.get() }
                val component = SystemComponent(run.job, mapOf("x-jobRun" to run.id.toString()))
                TenantContext.run(run.tenantId, null) {
                    SystemComponent.run(component) { attemptScope(run) { definition.code.run(context) } }
                }
                if (attempt.timedOut.get()) timedOut(definition, run) else AttemptOutcome.Succeeded
            } catch (exception: Throwable) {
                if (exception is VirtualMachineError) throw exception
                if (attempt.timedOut.get()) {
                    timedOut(
                        definition,
                        run,
                    )
                } else {
                    failed(definition, run, JobRuns.summary(exception), clock.instant())
                }
            } finally {
                attempt.thread = null
                Thread.interrupted()
            }
        try {
            if (!store.finish(run, outcome, clock.instant())) {
                logger.log(System.Logger.Level.INFO, "Run ${run.id} (${run.job}) was taken over; attempt ${run.attempt} ended unrecorded")
            }
        } catch (exception: RuntimeException) {
            // The heartbeat has stopped: another instance takes the attempt over after the timeout.
            logger.log(System.Logger.Level.ERROR, "The end of attempt ${run.attempt} of run ${run.id} could not be recorded", exception)
        } finally {
            attempts.remove(run.id)
            if (run.trigger == JobTrigger.QUEUE && entriesWaiting) work.release()
        }
    }

    private fun timedOut(
        definition: Definition,
        run: JobRunRecord,
    ): AttemptOutcome = failed(definition, run, "The attempt exceeded its timeout of ${definition.manifest.timeout}.", clock.instant())

    private fun failed(
        definition: Definition,
        run: JobRunRecord,
        error: String,
        now: Instant,
    ): AttemptOutcome.Failed {
        val retryAt = if (run.attempt < run.maxAttempts) now + backoff(definition.manifest.retry.backoff, run.attempt + 1) else null
        return AttemptOutcome.Failed(error.take(JobRuns.MAX_ERROR_LENGTH), retryAt)
    }

    private fun <T> guarded(
        what: String,
        block: () -> T,
    ): T? =
        try {
            block()
        } catch (
            @Suppress("TooGenericExceptionCaught") exception: RuntimeException,
        ) {
            logger.log(System.Logger.Level.ERROR, "The scheduler failed $what", exception)
            null
        }

    public companion object {
        /** The shortest timeout of a job: a third of it is the heartbeat interval, written by a supervision of every second. */
        public val MIN_TIMEOUT: Duration = Duration.ofSeconds(10)

        /** The longest wait before a retry. */
        public val MAX_BACKOFF: Duration = Duration.ofHours(1)

        private const val HEARTBEATS_PER_TIMEOUT = 3L
        private const val MAX_DOUBLINGS = 20

        /** The wait before attempt [attempt] (2 or more): `backoff × 2^(attempt−2)`, at most one hour. */
        public fun backoff(
            backoff: Duration,
            attempt: Int,
        ): Duration {
            val factor = 1L shl (attempt - 2).coerceIn(0, MAX_DOUBLINGS)
            return if (backoff > MAX_BACKOFF.dividedBy(factor)) MAX_BACKOFF else minOf(backoff.multipliedBy(factor), MAX_BACKOFF)
        }
    }
}
