package com.eolentislabs.eolent.jobs.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.jobs.application.JobsStore
import com.eolentislabs.eolent.jobs.application.RunFilter
import com.eolentislabs.eolent.jobs.application.RunPage
import com.eolentislabs.eolent.jobs.application.RunPosition
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.jobs.JobTrigger
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.scheduler.AttemptOutcome
import com.eolentislabs.eolent.scheduler.ClaimResult
import com.eolentislabs.eolent.scheduler.JobRunRecord
import com.eolentislabs.eolent.scheduler.JobRunStarter
import com.eolentislabs.eolent.scheduler.JobRunStatus
import com.eolentislabs.eolent.scheduler.JobRuns
import com.eolentislabs.eolent.scheduler.JobScheduleState
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.sql.ResultSet
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The jobs' tables on PostgreSQL and MySQL. Every change of a run is conditional on the status and attempt the caller
 * read (`where id = ? and status = ? and attempt = ?`), so two instances never take the same attempt; the claim of an
 * occurrence and of the job's lock are unique inserts, which behave the same on both databases (hub ADR 0019).
 *
 * The run table holds host and tenant runs, so its JDBC adds the tenant condition itself: [get] and [list] always name
 * the tenant key, and the scheduler's own scans ([due], [stalled]) read across tenants on purpose, each run then
 * bound to its own tenant. A run's end and its failure event commit in one unit of work, in the run's tenant.
 */
@Suppress("TooManyFunctions") // The store of the scheduler and of the module's operations, over the same rows.
public class JdbcJobsStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val unitOfWork: UnitOfWork,
) : JobsStore {
    override fun schedule(
        job: String,
        tenantKey: UUID,
    ): JobScheduleState? =
        jdbc
            .sql("select job, tenant_key, cursor_at, known_since, paused from eolent_job_schedule where job = ? and tenant_key = ?")
            .args(job, vendor.uuid(tenantKey))
            .query { rs, row -> schedule(rs, row) }
            .optional()
            .orElse(null)

    override fun createSchedule(
        job: String,
        tenantKey: UUID,
        knownSince: Instant,
    ): JobScheduleState {
        // An upsert that leaves an existing row alone: no statement fails, so it is safe inside a caller's transaction too
        // (on PostgreSQL a failed statement aborts the transaction). Another instance's row, if it came first, is the state.
        val insert = "insert into eolent_job_schedule (job, tenant_key, cursor_at, known_since, paused) values (?, ?, ?, ?, ?)"
        val sql =
            when (vendor) {
                SqlVendor.POSTGRESQL -> "$insert on conflict (job, tenant_key) do nothing"
                SqlVendor.MYSQL -> "$insert on duplicate key update job = job"
            }
        jdbc.sql(sql).args(job, vendor.uuid(tenantKey), null, vendor.instant(micros(knownSince)), false).update()
        return checkNotNull(schedule(job, tenantKey))
    }

    override fun moveCursor(
        job: String,
        tenantKey: UUID,
        expected: Instant?,
        to: Instant,
    ): Boolean {
        val condition = if (expected == null) "cursor_at is null" else "cursor_at = ?"
        val args = listOfNotNull(vendor.instant(micros(to)), job, vendor.uuid(tenantKey), expected?.let { vendor.instant(micros(it)) })
        return jdbc
            .sql("update eolent_job_schedule set cursor_at = ? where job = ? and tenant_key = ? and $condition")
            .args(*args.toTypedArray())
            .update() == 1
    }

    override fun claim(run: JobRunRecord): ClaimResult =
        try {
            unitOfWork.run { insertInTransaction(run) }
            ClaimResult.CLAIMED
        } catch (_: UniqueViolationException) {
            // Read back in a statement of its own, after the failed transaction was rolled back: constraint names in the
            // errors differ per database, the rows do not.
            if (exists(run.job, run.tenantKey, run.scheduledAt)) ClaimResult.TAKEN else ClaimResult.BUSY
        }

    override fun insertInTransaction(run: JobRunRecord) {
        insert(run.copy(status = JobRunStatus.QUEUED, attempt = 1))
        jdbc
            .sql("insert into eolent_job_active (job, tenant_key, run_id) values (?, ?, ?)")
            .args(run.job, vendor.uuid(run.tenantKey), vendor.uuid(run.id))
            .update()
    }

    override fun recordSkipped(run: JobRunRecord): Boolean =
        try {
            insert(run.copy(status = JobRunStatus.SKIPPED))
            true
        } catch (exception: DataIntegrityViolationException) {
            UniqueViolations.read(exception) ?: throw exception
            false
        }

    override fun exists(
        job: String,
        tenantKey: UUID,
        scheduledAt: Instant,
    ): Boolean =
        jdbc
            .sql("select count(*) from eolent_job_run where job = ? and tenant_key = ? and scheduled_at = ?")
            .args(job, vendor.uuid(tenantKey), vendor.instant(micros(scheduledAt)))
            .query(Int::class.javaObjectType)
            .single() > 0

    override fun due(
        now: Instant,
        limit: Int,
    ): List<JobRunRecord> =
        jdbc
            .sql(
                "$SELECT where trigger_kind <> ? and (status = ? or (status = ? and next_attempt_at <= ?)) " +
                    "order by coalesce(next_attempt_at, scheduled_at), id limit ?",
            ).args(
                JobTrigger.QUEUE.wireName,
                JobRunStatus.QUEUED.wireName,
                JobRunStatus.RETRY_WAITING.wireName,
                vendor.instant(now),
                limit,
            ).query { rs, row -> run(rs, row) }
            .list()

    override fun dueEntryTenants(
        now: Instant,
        jobs: Collection<String>,
    ): List<UUID> =
        if (jobs.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql("select distinct r.tenant_key from eolent_job_run r where ${dueEntry(jobs)}")
                .args(*dueEntryArgs(now, jobs))
                .query { rs, _ -> checkNotNull(vendor.uuid(rs, "tenant_key")) }
                .list()
        }

    override fun dueEntries(
        tenantKey: UUID,
        now: Instant,
        jobs: Collection<String>,
        limit: Int,
    ): List<JobRunRecord> =
        if (jobs.isEmpty()) {
            emptyList()
        } else {
            jdbc
                .sql(
                    "$SELECT r where ${dueEntry(
                        jobs,
                    )} and r.tenant_key = ? order by coalesce(r.next_attempt_at, r.scheduled_at), r.id limit ?",
                ).args(*dueEntryArgs(now, jobs), vendor.uuid(tenantKey), limit)
                .query { rs, row -> run(rs, row) }
                .list()
        }

    // The due entries of jobs that are not paused under their tenant key.
    private fun dueEntry(jobs: Collection<String>): String =
        "r.trigger_kind = ? and r.job in (${jobs.joinToString { "?" }}) " +
            "and (r.status = ? or (r.status = ? and r.next_attempt_at <= ?)) and not exists " +
            "(select 1 from eolent_job_schedule s where s.job = r.job and s.tenant_key = r.tenant_key and s.paused = ?)"

    private fun dueEntryArgs(
        now: Instant,
        jobs: Collection<String>,
    ): Array<Any> =
        (
            listOf<Any>(JobTrigger.QUEUE.wireName) + jobs +
                listOf(JobRunStatus.QUEUED.wireName, JobRunStatus.RETRY_WAITING.wireName, checkNotNull(vendor.instant(now)), true)
        ).toTypedArray()

    override fun addEntry(run: JobRunRecord) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "An entry is added with the change that causes it: add it inside a unit of work."
        }
        insert(run.copy(status = JobRunStatus.QUEUED, attempt = 1))
    }

    override fun requeue(
        id: UUID,
        tenantKey: UUID,
        now: Instant,
    ): Boolean = requeueWhere("id = ? and tenant_key = ?", listOf(vendor.uuid(id), vendor.uuid(tenantKey)), now) == 1

    override fun requeueFailed(
        job: String,
        tenantKey: UUID,
        failedBy: Instant,
        now: Instant,
        batch: Int,
    ): Int {
        val ids =
            jdbc
                .sql(
                    "select id from eolent_job_run where tenant_key = ? and job = ? and trigger_kind = ? and status = ? " +
                        "and finished_at <= ? order by finished_at, id limit ?",
                ).args(
                    vendor.uuid(tenantKey),
                    job,
                    JobTrigger.QUEUE.wireName,
                    JobRunStatus.FAILED.wireName,
                    vendor.instant(micros(failedBy)),
                    batch,
                ).query { rs, _ -> vendor.uuid(rs, "id") }
                .list()
        if (ids.isEmpty()) return 0
        return requeueWhere("id in (${ids.joinToString { "?" }})", ids.map { vendor.uuid(it) }, now)
    }

    // A new set of attempts, counted from the first; the id and the key stay. Only an entry that is still failed.
    private fun requeueWhere(
        condition: String,
        args: List<Any?>,
        now: Instant,
    ): Int {
        val values =
            listOf(JobRunStatus.QUEUED.wireName, vendor.instant(micros(now)), TraceContext.newTrace().traceparent) + args +
                listOf(JobTrigger.QUEUE.wireName, JobRunStatus.FAILED.wireName)
        return jdbc
            .sql(
                "update eolent_job_run set status = ?, attempt = 1, next_attempt_at = ?, traceparent = ?, started_at = null, " +
                    "finished_at = null, error = null where $condition and trigger_kind = ? and status = ?",
            ).args(*values.toTypedArray())
            .update()
    }

    override fun stalled(
        job: String,
        heartbeatBefore: Instant,
        limit: Int,
    ): List<JobRunRecord> =
        jdbc
            .sql("$SELECT where job = ? and status = ? and heartbeat_at < ? order by heartbeat_at, id limit ?")
            .args(job, JobRunStatus.RUNNING.wireName, vendor.instant(heartbeatBefore), limit)
            .query { rs, row -> run(rs, row) }
            .list()

    override fun start(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): JobRunRecord? {
        if (run.status != JobRunStatus.QUEUED && run.status != JobRunStatus.RETRY_WAITING) return null
        val attempt = if (run.status == JobRunStatus.RETRY_WAITING) run.attempt + 1 else run.attempt
        val at = vendor.instant(micros(now))
        val updated =
            jdbc
                .sql(
                    "update eolent_job_run set status = ?, attempt = ?, started_at = coalesce(started_at, ?), heartbeat_at = ?, " +
                        "next_attempt_at = null, owner_name = ? where id = ? and status = ? and attempt = ?",
                ).args(JobRunStatus.RUNNING.wireName, attempt, at, at, owner, vendor.uuid(run.id), run.status.wireName, run.attempt)
                .update()
        if (updated != 1) return null
        return jdbc
            .sql("$SELECT where id = ?")
            .args(vendor.uuid(run.id))
            .query { rs, row -> run(rs, row) }
            .single()
    }

    override fun heartbeat(
        run: JobRunRecord,
        owner: String,
        now: Instant,
    ): Boolean =
        jdbc
            .sql("update eolent_job_run set heartbeat_at = ? where id = ? and status = ? and attempt = ? and owner_name = ?")
            .args(vendor.instant(micros(now)), vendor.uuid(run.id), JobRunStatus.RUNNING.wireName, run.attempt, owner)
            .update() == 1

    override fun finish(
        run: JobRunRecord,
        outcome: AttemptOutcome,
        now: Instant,
    ): Boolean =
        inTenantOf(run) {
            unitOfWork.run { outbox ->
                val at = vendor.instant(micros(now))
                val (status, next, error) =
                    when (outcome) {
                        AttemptOutcome.Succeeded -> {
                            Triple(JobRunStatus.SUCCEEDED, null, null)
                        }

                        is AttemptOutcome.Failed -> {
                            val status = if (outcome.retryAt == null) JobRunStatus.FAILED else JobRunStatus.RETRY_WAITING
                            Triple(status, outcome.retryAt, outcome.error)
                        }
                    }
                val ended = !status.isInProgress
                val updated =
                    jdbc
                        .sql(
                            "update eolent_job_run set status = ?, next_attempt_at = ?, finished_at = ?, error = ?, " +
                                "owner_name = null where id = ? and status = ? and attempt = ?",
                        ).args(
                            status.wireName,
                            vendor.instant(next?.let(::micros)),
                            if (ended) at else null,
                            error?.take(JobRuns.MAX_ERROR_LENGTH),
                            vendor.uuid(run.id),
                            JobRunStatus.RUNNING.wireName,
                            run.attempt,
                        ).update()
                if (updated != 1) return@run false
                if (ended) {
                    jdbc
                        .sql("delete from eolent_job_active where job = ? and tenant_key = ? and run_id = ?")
                        .args(run.job, vendor.uuid(run.tenantKey), vendor.uuid(run.id))
                        .update()
                }
                if (status == JobRunStatus.FAILED) {
                    val type = if (run.tenantId == null) HOST_FAILED else RUN_FAILED
                    // An entry's event also says what it was to work on.
                    val data =
                        mapOf(
                            "jobRunId" to run.id.toString(),
                            "job" to run.job,
                            "scheduledAt" to run.scheduledAt.toString(),
                            "attempt" to run.attempt,
                            "error" to error,
                        ) + listOfNotNull(run.key?.let { "key" to it })
                    outbox.publish(type, data, run.id.toString())
                }
                true
            }
        }

    override fun get(
        id: UUID,
        tenantKey: UUID,
    ): JobRunRecord? =
        jdbc
            .sql("$SELECT where id = ? and tenant_key = ?")
            .args(vendor.uuid(id), vendor.uuid(tenantKey))
            .query { rs, row -> run(rs, row) }
            .optional()
            .orElse(null)

    override fun list(
        tenantKey: UUID,
        filter: RunFilter,
        limit: Int,
        after: RunPosition?,
    ): RunPage {
        val where = mutableListOf("tenant_key = ?")
        val args = mutableListOf<Any?>(vendor.uuid(tenantKey))
        if (filter.jobs.isNotEmpty()) {
            where += "job in (${filter.jobs.joinToString { "?" }})"
            args.addAll(filter.jobs)
        }
        if (filter.statuses.isNotEmpty()) {
            where += "status in (${filter.statuses.joinToString { "?" }})"
            args.addAll(filter.statuses.map { it.wireName })
        }
        filter.from?.let {
            where += "scheduled_at ${if (filter.fromInclusive) ">=" else ">"} ?"
            args.add(vendor.instant(it))
        }
        filter.to?.let {
            where += "scheduled_at ${if (filter.toInclusive) "<=" else "<"} ?"
            args.add(vendor.instant(it))
        }
        after?.let {
            where += "(scheduled_at < ? or (scheduled_at = ? and id < ?))"
            args.addAll(listOf(vendor.instant(it.scheduledAt), vendor.instant(it.scheduledAt), vendor.uuid(it.id)))
        }
        val rows =
            jdbc
                .sql("$SELECT where ${where.joinToString(" and ")} order by scheduled_at desc, id desc limit ?")
                .args(*(args + (limit + 1)).toTypedArray())
                .query { rs, row -> run(rs, row) }
                .list()
        return RunPage(rows.take(limit), rows.size > limit)
    }

    override fun schedules(tenantKey: UUID): List<JobScheduleState> =
        jdbc
            .sql("select job, tenant_key, cursor_at, known_since, paused from eolent_job_schedule where tenant_key = ?")
            .args(vendor.uuid(tenantKey))
            .query { rs, row -> schedule(rs, row) }
            .list()

    override fun setPaused(
        job: String,
        tenantKey: UUID,
        paused: Boolean,
        now: Instant,
    ) {
        val sql =
            if (paused) {
                "update eolent_job_schedule set paused = ? where job = ? and tenant_key = ?"
            } else {
                "update eolent_job_schedule set paused = ?, cursor_at = ? where job = ? and tenant_key = ?"
            }
        val key = vendor.uuid(tenantKey)
        val args = if (paused) listOf(true, job, key) else listOf(false, vendor.instant(micros(now)), job, key)
        jdbc.sql(sql).args(*args.toTypedArray()).update()
    }

    override fun prune(
        before: Instant,
        limit: Int,
    ): Int {
        val ids =
            jdbc
                .sql(
                    "select id from eolent_job_run where status in (?, ?, ?) and coalesce(finished_at, scheduled_at) < ? " +
                        "order by id limit ?",
                ).args(
                    JobRunStatus.SUCCEEDED.wireName,
                    JobRunStatus.FAILED.wireName,
                    JobRunStatus.SKIPPED.wireName,
                    vendor.instant(before),
                    limit,
                ).query { rs, _ -> vendor.uuid(rs, "id") }
                .list()
        if (ids.isEmpty()) return 0
        return jdbc
            .sql("delete from eolent_job_run where id in (${ids.joinToString { "?" }})")
            .args(*ids.map { vendor.uuid(it) }.toTypedArray())
            .update()
    }

    private fun insert(run: JobRunRecord) {
        jdbc
            .sql(
                "insert into eolent_job_run (id, job, tenant_key, tenant_id, scheduled_at, trigger_kind, started_by_type, started_by_id, " +
                    "status, attempt, max_attempts, started_at, finished_at, next_attempt_at, heartbeat_at, owner_name, error, " +
                    "traceparent, entry_id, entry_key) " +
                    "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).args(
                vendor.uuid(run.id),
                run.job,
                vendor.uuid(run.tenantKey),
                vendor.uuid(run.tenantId),
                vendor.instant(micros(run.scheduledAt)),
                run.trigger.wireName,
                run.startedBy?.type,
                vendor.uuid(run.startedBy?.id),
                run.status.wireName,
                run.attempt,
                run.maxAttempts,
                vendor.instant(run.startedAt?.let(::micros)),
                vendor.instant(run.finishedAt?.let(::micros)),
                vendor.instant(run.nextAttemptAt?.let(::micros)),
                vendor.instant(run.heartbeatAt?.let(::micros)),
                run.owner,
                run.error,
                run.traceparent,
                vendor.uuid(if (run.trigger == JobTrigger.QUEUE) run.id else JobRuns.HOST_TENANT_KEY),
                run.key,
            ).update()
    }

    private fun run(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): JobRunRecord =
        JobRunRecord(
            id = checkNotNull(vendor.uuid(rs, "id")),
            job = rs.getString("job"),
            tenantId = vendor.uuid(rs, "tenant_id"),
            scheduledAt = checkNotNull(vendor.instant(rs, "scheduled_at")),
            trigger = checkNotNull(JobTrigger.fromWireName(rs.getString("trigger_kind"))),
            status = checkNotNull(JobRunStatus.fromWireName(rs.getString("status"))),
            attempt = rs.getInt("attempt"),
            maxAttempts = rs.getInt("max_attempts"),
            startedBy = rs.getString("started_by_type")?.let { JobRunStarter(it, vendor.uuid(rs, "started_by_id")) },
            startedAt = vendor.instant(rs, "started_at"),
            finishedAt = vendor.instant(rs, "finished_at"),
            nextAttemptAt = vendor.instant(rs, "next_attempt_at"),
            heartbeatAt = vendor.instant(rs, "heartbeat_at"),
            owner = rs.getString("owner_name"),
            error = rs.getString("error"),
            traceparent = rs.getString("traceparent"),
            key = rs.getString("entry_key"),
        )

    private fun schedule(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): JobScheduleState =
        JobScheduleState(
            job = rs.getString("job"),
            tenantKey = checkNotNull(vendor.uuid(rs, "tenant_key")),
            cursor = vendor.instant(rs, "cursor_at"),
            knownSince = checkNotNull(vendor.instant(rs, "known_since")),
            paused = rs.getBoolean("paused"),
        )

    // The failure event carries the run's tenant: the unit of work runs in it (none for a host run).
    private fun <T> inTenantOf(
        run: JobRunRecord,
        block: () -> T,
    ): T =
        when {
            TenantContext.currentTenantId == run.tenantId && TenantContext.currentCaller == null -> block()
            run.tenantId != null -> TenantContext.inTenant(run.tenantId!!, block)
            else -> TenantContext.run(null, null, block)
        }

    private companion object {
        const val RUN_FAILED = "jobs.run.failed"
        const val HOST_FAILED = "jobs.host-run.failed"
        const val SELECT =
            "select id, job, tenant_id, scheduled_at, trigger_kind, started_by_type, started_by_id, status, attempt, max_attempts, " +
                "started_at, finished_at, next_attempt_at, heartbeat_at, owner_name, error, traceparent, entry_key from eolent_job_run"

        // Microseconds: what both databases keep, so a value read back equals the one written.
        fun micros(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)
    }
}
