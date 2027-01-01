package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import java.time.Instant
import java.util.UUID

/**
 * A [JobRunStore] in memory, with the same keys and conditions as the jobs module's database store: for tests of the
 * scheduler and of jobs, and for a single instance that keeps no history. Failure events are not published; [failed]
 * lists the runs that ended `failed`.
 */
@Suppress("TooManyFunctions") // One method per method of the store, and what tests read.
public class InMemoryJobRunStore : JobRunStore {
    private val lock = Any()
    private val runs = LinkedHashMap<UUID, JobRunRecord>()
    private val locks = HashSet<Pair<String, UUID>>()
    private val schedules = HashMap<Pair<String, UUID>, JobScheduleState>()
    private val failedRuns = mutableListOf<JobRunRecord>()

    /** Every run, in the order they were inserted. */
    public val all: List<JobRunRecord> get() = synchronized(lock) { runs.values.toList() }

    /** The runs that ended `failed`, in order. */
    public val failed: List<JobRunRecord> get() = synchronized(lock) { failedRuns.toList() }

    /** Adds an entry of a queued job; entries take no lock and never collide with each other. */
    public fun addEntry(run: JobRunRecord): Unit =
        synchronized(lock) {
            runs[run.id] = run.copy(status = JobRunStatus.QUEUED, attempt = 1)
        }

    /** Pauses or resumes [job] for [tenantKey]; resuming moves the cursor to [now], as the jobs module does. */
    public fun setPaused(
        job: String,
        tenantKey: UUID,
        paused: Boolean,
        now: Instant,
    ): Unit =
        synchronized(lock) {
            val state = schedules[job to tenantKey] ?: JobScheduleState(job, tenantKey, null, now)
            schedules[job to tenantKey] = if (paused) state.copy(paused = true) else state.copy(paused = false, cursor = now)
        }

    override fun schedule(
        job: String,
        tenantKey: UUID,
    ): JobScheduleState? = synchronized(lock) { schedules[job to tenantKey] }

    override fun createSchedule(
        job: String,
        tenantKey: UUID,
        knownSince: Instant,
    ): JobScheduleState = synchronized(lock) { schedules.getOrPut(job to tenantKey) { JobScheduleState(job, tenantKey, null, knownSince) } }

    override fun moveCursor(
        job: String,
        tenantKey: UUID,
        expected: Instant?,
        to: Instant,
    ): Boolean =
        synchronized(lock) {
            val state = schedules[job to tenantKey] ?: return false
            if (state.cursor != expected) return false
            schedules[job to tenantKey] = state.copy(cursor = to)
            true
        }

    override fun claim(run: JobRunRecord): ClaimResult =
        synchronized(lock) {
            when {
                runs.values.any { it.job == run.job && it.tenantKey == run.tenantKey && it.scheduledAt == run.scheduledAt } -> {
                    ClaimResult.TAKEN
                }

                (run.job to run.tenantKey) in locks -> {
                    ClaimResult.BUSY
                }

                else -> {
                    runs[run.id] = run.copy(status = JobRunStatus.QUEUED, attempt = 1)
                    locks += run.job to run.tenantKey
                    ClaimResult.CLAIMED
                }
            }
        }

    override fun recordSkipped(run: JobRunRecord): Boolean =
        synchronized(lock) {
            if (runs.values.any { it.job == run.job && it.tenantKey == run.tenantKey && it.scheduledAt == run.scheduledAt }) return false
            runs[run.id] = run.copy(status = JobRunStatus.SKIPPED)
            true
        }

    override fun due(
        now: Instant,
        limit: Int,
    ): List<JobRunRecord> =
        synchronized(lock) {
            runs.values
                .filter { it.trigger != JobTrigger.QUEUE && isDue(it, now) }
                .sortedBy { it.nextAttemptAt ?: it.scheduledAt }
                .take(limit)
        }

    override fun dueEntryTenants(
        now: Instant,
        jobs: Collection<String>,
    ): List<UUID> = synchronized(lock) { waitingEntries(now, jobs).map { it.tenantKey }.distinct() }

    override fun dueEntries(
        tenantKey: UUID,
        now: Instant,
        jobs: Collection<String>,
        limit: Int,
    ): List<JobRunRecord> =
        synchronized(lock) {
            waitingEntries(now, jobs)
                .filter { it.tenantKey == tenantKey }
                .sortedBy { it.nextAttemptAt ?: it.scheduledAt }
                .take(limit)
        }

    private fun isDue(
        run: JobRunRecord,
        now: Instant,
    ): Boolean =
        run.status == JobRunStatus.QUEUED ||
            (run.status == JobRunStatus.RETRY_WAITING && run.nextAttemptAt != null && run.nextAttemptAt <= now)

    private fun waitingEntries(
        now: Instant,
        jobs: Collection<String>,
    ): List<JobRunRecord> =
        runs.values.filter {
            it.trigger == JobTrigger.QUEUE && it.job in jobs && isDue(it, now) && schedules[it.job to it.tenantKey]?.paused != true
        }

    override fun stalled(
        job: String,
        heartbeatBefore: Instant,
        limit: Int,
    ): List<JobRunRecord> =
        synchronized(lock) {
            runs.values
                .filter { it.job == job && it.status == JobRunStatus.RUNNING && (it.heartbeatAt ?: Instant.MIN) < heartbeatBefore }
                .sortedBy { it.heartbeatAt ?: Instant.MIN }
                .take(limit)
        }

    override fun start(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): JobRunRecord? =
        synchronized(lock) {
            val current = runs[run.id] ?: return null
            val startable = current.status == JobRunStatus.QUEUED || current.status == JobRunStatus.RETRY_WAITING
            if (!startable || current.status != run.status || current.attempt != run.attempt) return null
            val attempt = if (current.status == JobRunStatus.RETRY_WAITING) current.attempt + 1 else current.attempt
            val started =
                current.copy(
                    status = JobRunStatus.RUNNING,
                    attempt = attempt,
                    startedAt = current.startedAt ?: now,
                    heartbeatAt = now,
                    nextAttemptAt = null,
                    owner = owner,
                )
            runs[run.id] = started
            started
        }

    override fun heartbeat(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): Boolean =
        synchronized(lock) {
            val current = runs[run.id] ?: return false
            if (current.status != JobRunStatus.RUNNING || current.attempt != run.attempt || current.owner != owner) return false
            runs[run.id] = current.copy(heartbeatAt = now)
            true
        }

    override fun finish(
        run: JobRunRecord,
        outcome: AttemptOutcome,
        now: Instant,
    ): Boolean =
        synchronized(lock) {
            val current = runs[run.id] ?: return false
            if (current.status != JobRunStatus.RUNNING || current.attempt != run.attempt) return false
            val ended =
                when (outcome) {
                    AttemptOutcome.Succeeded -> {
                        current.copy(status = JobRunStatus.SUCCEEDED, finishedAt = now, error = null, owner = null)
                    }

                    is AttemptOutcome.Failed -> {
                        if (outcome.retryAt != null) {
                            current.copy(
                                status = JobRunStatus.RETRY_WAITING,
                                nextAttemptAt = outcome.retryAt,
                                error = outcome.error,
                                owner = null,
                            )
                        } else {
                            current.copy(status = JobRunStatus.FAILED, finishedAt = now, error = outcome.error, owner = null)
                        }
                    }
                }
            runs[run.id] = ended
            if (!ended.status.isInProgress) locks -= run.job to run.tenantKey
            if (ended.status == JobRunStatus.FAILED) failedRuns += ended
            true
        }
}
