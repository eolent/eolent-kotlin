package com.eolentislabs.eolent.jobs.application

import com.eolentislabs.eolent.jobs.domain.Holiday
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStatus
import com.eolentislabs.eolent.scheduler.JobRunStore
import com.eolentislabs.eolent.scheduler.JobScheduleState
import java.time.Instant
import java.util.UUID

/** The position after which a page of runs starts: newest first by occurrence, then by id. */
public data class RunPosition(
    val scheduledAt: Instant,
    val id: UUID,
)

/** A page of runs. */
public data class RunPage(
    val items: List<JobRunRecord>,
    val hasMore: Boolean,
)

/** What the list of runs filters by; an empty set is no filter. */
public data class RunFilter(
    val jobs: Set<String> = emptySet(),
    val statuses: Set<JobRunStatus> = emptySet(),
    val from: Instant? = null,
    val fromInclusive: Boolean = true,
    val to: Instant? = null,
    val toInclusive: Boolean = true,
)

/**
 * The runs, locks and schedule states, on the database. Beyond the scheduler's [JobRunStore], it reads runs for the API
 * (always of one tenant key: the API never reads across tenants) and inserts a run started by a person or by code in
 * the caller's unit of work, with its idempotency claim and audit entry.
 */
public interface JobsStore : JobRunStore {
    public fun get(
        id: UUID,
        tenantKey: UUID,
    ): JobRunRecord?

    public fun list(
        tenantKey: UUID,
        filter: RunFilter,
        limit: Int,
        after: RunPosition?,
    ): RunPage

    /** The states of every job of [tenantKey]. */
    public fun schedules(tenantKey: UUID): List<JobScheduleState>

    /**
     * Pauses or resumes [job] for [tenantKey]. Resuming moves the cursor to [now]: occurrences that fell while paused are
     * not missed runs (hub `spec/jobs.md` section 5).
     */
    public fun setPaused(
        job: String,
        tenantKey: UUID,
        paused: Boolean,
        now: Instant,
    )

    /**
     * Inserts [run] (`queued`) and its job's lock in the active transaction of a unit of work.
     *
     * @throws com.eolentislabs.eolent.kernel.persistence.UniqueViolationException the key or the lock is taken.
     */
    public fun insertInTransaction(run: JobRunRecord)

    /**
     * Inserts an entry of a queued job in the active transaction of a unit of work; no lock, entries do not overlap-block.
     */
    public fun addEntry(run: JobRunRecord)

    /**
     * Puts the failed entry [id] of [tenantKey] back in the queue with a new set of attempts, in the active transaction;
     * false when there is no such failed entry.
     */
    public fun requeue(
        id: UUID,
        tenantKey: UUID,
        now: Instant,
    ): Boolean

    /** The same for at most [batch] entries of [job] that had failed by [failedBy]; returns how many. */
    public fun requeueFailed(
        job: String,
        tenantKey: UUID,
        failedBy: Instant,
        now: Instant,
        batch: Int,
    ): Int

    /** Whether a run with this key exists. */
    public fun exists(
        job: String,
        tenantKey: UUID,
        scheduledAt: Instant,
    ): Boolean

    /** Deletes ended runs that finished before [before], at most [limit]; returns how many. */
    public fun prune(
        before: Instant,
        limit: Int,
    ): Int
}

/** The tenants' holiday overrides. Every call is in the current tenant. */
public interface HolidayStore {
    public fun list(): List<Holiday>

    /**
     * Adds [holiday] in the active transaction.
     *
     * @throws com.eolentislabs.eolent.kernel.persistence.UniqueViolationException the tenant has an override of that
     * calendar on that day.
     */
    public fun add(holiday: Holiday)

    public fun get(id: UUID): Holiday?

    /** Removes the override in the active transaction; false when there is none. */
    public fun remove(id: UUID): Boolean

    /** The overrides of [tenantId] changed and the change committed: what was read of them before is stale. */
    public fun changed(tenantId: UUID) {}
}
