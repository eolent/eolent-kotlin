package com.eolentislabs.eolent.scheduler

import java.time.Instant
import java.util.UUID

/**
 * A [JobRunStore] in memory, with the same keys and conditions as the jobs module's database store: for tests of the
 * scheduler and of jobs, and for a single instance that keeps no history. Failure events are not published; [failed]
 * lists the runs that ended `failed`.
 */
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
                .filter {
                    it.status == JobRunStatus.QUEUED ||
                        (it.status == JobRunStatus.RETRY_WAITING && it.nextAttemptAt != null && it.nextAttemptAt <= now)
                }.sortedBy { it.nextAttemptAt ?: it.scheduledAt }
                .take(limit)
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
