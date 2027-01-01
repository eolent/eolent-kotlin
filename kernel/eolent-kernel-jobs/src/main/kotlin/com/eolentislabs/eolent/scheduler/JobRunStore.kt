package com.eolentislabs.eolent.scheduler

import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import java.time.Instant
import java.util.UUID

/** The status of a run (hub `spec/jobs.md` section 4). */
public enum class JobRunStatus(
    public val wireName: String,
) {
    QUEUED("queued"),
    RUNNING("running"),
    RETRY_WAITING("retryWaiting"),
    SUCCEEDED("succeeded"),
    FAILED("failed"),
    SKIPPED("skipped"),
    ;

    /** Whether a run in this status holds the job's overlap lock. */
    public val isInProgress: Boolean get() = this == QUEUED || this == RUNNING || this == RETRY_WAITING

    public companion object {
        public fun fromWireName(value: String): JobRunStatus? = entries.firstOrNull { it.wireName == value }
    }
}

/** Who started a `manual` run, as in the audit log contract's actor (`type`, `id`). */
public data class JobRunStarter(
    val type: String,
    val id: UUID?,
)

/** A run as the store keeps it. */
public data class JobRunRecord(
    val id: UUID,
    val job: String,
    /** Null for a `host` job; the store's key uses [JobRuns.HOST_TENANT_KEY] then. */
    val tenantId: UUID?,
    val scheduledAt: Instant,
    val trigger: JobTrigger,
    val status: JobRunStatus,
    /** The current or last attempt, from 1. */
    val attempt: Int,
    val maxAttempts: Int,
    val startedBy: JobRunStarter? = null,
    val startedAt: Instant? = null,
    val finishedAt: Instant? = null,
    val nextAttemptAt: Instant? = null,
    val heartbeatAt: Instant? = null,
    /** The instance running the attempt. */
    val owner: String? = null,
    val error: String? = null,
    val traceparent: String? = null,
    /** For an entry of a queued job, what to work on; null otherwise. */
    val key: String? = null,
) {
    val tenantKey: UUID get() = JobRuns.tenantKey(tenantId)
}

/** A job's state for one target (a tenant, or the host): the cursor of claimed occurrences and the paused flag. */
public data class JobScheduleState(
    val job: String,
    val tenantKey: UUID,
    /** The last occurrence the scheduler decided on; null before the first. */
    val cursor: Instant?,
    /** When the job became known to the target: occurrences before it are never missed runs. */
    val knownSince: Instant,
    val paused: Boolean = false,
)

/** The outcome of claiming an occurrence or a start. */
public enum class ClaimResult {
    /** This instance inserted the run and the job's lock: it owns the run. */
    CLAIMED,

    /** A run with the same key exists: another instance has the occurrence. */
    TAKEN,

    /** The key was free, but a run of the job for that target is in progress. */
    BUSY,
}

/** How an attempt ended. */
public sealed interface AttemptOutcome {
    public data object Succeeded : AttemptOutcome

    /** A failed attempt: retried at [retryAt], or the run's last when it is null. */
    public data class Failed(
        val error: String,
        val retryAt: Instant?,
    ) : AttemptOutcome
}

/**
 * Where runs, locks and schedule states are kept. The jobs module implements it on the database; every change of a run
 * is conditional on the status and the attempt the caller read, so two instances never take the same attempt (hub ADR
 * 0019, decision 3). Blocking: calls run on virtual threads.
 */
@Suppress("TooManyFunctions") // What a scheduler asks of its store; one implementation per place runs are kept.
public interface JobRunStore {
    /** The state of [job] for [tenantKey], or null when none was created. */
    public fun schedule(
        job: String,
        tenantKey: UUID,
    ): JobScheduleState?

    /** Creates the state with [knownSince] when there is none (another instance may have created it first) and returns it. */
    public fun createSchedule(
        job: String,
        tenantKey: UUID,
        knownSince: Instant,
    ): JobScheduleState

    /** Moves the cursor to [to] when it is still [expected]; false when another instance moved it. */
    public fun moveCursor(
        job: String,
        tenantKey: UUID,
        expected: Instant?,
        to: Instant,
    ): Boolean

    /**
     * Inserts [run] (status `queued`, attempt 1) and the job's lock for its target in one transaction, under the unique key
     * (job, tenant key, scheduledAt) of the run and (job, tenant key) of the lock.
     */
    public fun claim(run: JobRunRecord): ClaimResult

    /** Inserts [run] with status `skipped` and no lock; false when its key exists. */
    public fun recordSkipped(run: JobRunRecord): Boolean

    /**
     * Runs to start: `queued`, or `retryWaiting` whose next attempt is at or before [now]. Entries of queued jobs
     * (trigger `queue`) are never among them.
     */
    public fun due(
        now: Instant,
        limit: Int,
    ): List<JobRunRecord>

    /** The tenant keys that have a due entry of one of the queued [jobs] whose job is not paused for them. */
    public fun dueEntryTenants(
        now: Instant,
        jobs: Collection<String>,
    ): List<UUID>

    /** The due entries of [tenantKey] of the queued [jobs] not paused there, longest waiting first, at most [limit]. */
    public fun dueEntries(
        tenantKey: UUID,
        now: Instant,
        jobs: Collection<String>,
        limit: Int,
    ): List<JobRunRecord>

    /** `running` runs of [job] whose heartbeat is older than [heartbeatBefore], the oldest heartbeat first. */
    public fun stalled(
        job: String,
        heartbeatBefore: Instant,
        limit: Int,
    ): List<JobRunRecord>

    /**
     * Starts the next attempt of [run], read as `queued` or `retryWaiting`: `running`, the attempt (1 for a queued run,
     * one more for a retry), the start time if unset, the heartbeat and [owner]. Null when the run is no longer as read.
     */
    public fun start(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): JobRunRecord?

    /** Records a heartbeat of [run]'s attempt; false when the run is no longer `running` that attempt for [owner]. */
    public fun heartbeat(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): Boolean

    /**
     * Ends the attempt of [run], read as `running`: `succeeded`, `retryWaiting` or `failed`. An ended run releases the
     * job's lock, and a failed one publishes the failure event, in the same transaction. False when the run is no longer
     * `running` that attempt (another instance took it over).
     */
    public fun finish(
        run: JobRunRecord,
        outcome: AttemptOutcome,
        now: Instant,
    ): Boolean
}

/** Constants of the runs. */
public object JobRuns {
    /** The tenant key of a `host` job's runs: never NULL, because unique keys treat NULL differently per database. */
    public val HOST_TENANT_KEY: UUID = UUID(0, 0)

    /** The longest error summary kept on a run. */
    public const val MAX_ERROR_LENGTH: Int = 1000

    public fun tenantKey(tenantId: UUID?): UUID = tenantId ?: HOST_TENANT_KEY

    /** The error summary of [exception]: its type and message, cut to [MAX_ERROR_LENGTH]; never a stack trace. */
    public fun summary(exception: Throwable): String =
        listOfNotNull(exception.javaClass.simpleName, exception.message).joinToString(": ").take(MAX_ERROR_LENGTH)
}
