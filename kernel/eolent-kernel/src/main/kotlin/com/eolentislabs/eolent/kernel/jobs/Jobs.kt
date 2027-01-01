package com.eolentislabs.eolent.kernel.jobs

import java.time.Instant
import java.util.UUID

/**
 * The code of a job a module declares in its manifest (hub `spec/jobs.md`). It runs on a virtual thread, with the run's
 * tenant bound in the tenant context (none for a `host` job) and the `system` actor naming the job and the run. It must
 * be safe to run again for the same occurrence: an interrupted attempt is run again (hub ADR 0019, R3).
 */
public fun interface EolentJob {
    /** Runs one attempt. A thrown exception fails the attempt; [JobContext.checkNotCancelled] stops it when asked to. */
    public fun run(context: JobContext)
}

/** Registers the code of the manifest job [name]; a module provides one bean per job. */
public class JobRegistration(
    public val name: String,
    public val job: EolentJob,
)

/** How a run was started (hub `spec/jobs.md` section 4). */
public enum class JobTrigger(
    public val wireName: String,
) {
    SCHEDULE("schedule"),
    MANUAL("manual"),
    CODE("code"),

    /** An entry of a queued job, added with a change (hub `spec/jobs.md` section 9). */
    QUEUE("queue"),
    ;

    public companion object {
        public fun fromWireName(value: String): JobTrigger? = entries.firstOrNull { it.wireName == value }
    }
}

/** Thrown by [JobContext.checkNotCancelled] once the attempt was cancelled (its timeout passed, or it was taken over). */
public class JobCancelledException(
    message: String,
) : RuntimeException(message)

/** What one attempt of a run knows about itself. */
public class JobContext(
    public val jobName: String,
    public val runId: UUID,
    /** The run's tenant; null for a `host` job. */
    public val tenantId: UUID?,
    /** The occurrence, or the time a person or code asked for the run. */
    public val scheduledAt: Instant,
    public val trigger: JobTrigger,
    /** The number of this attempt, from 1. */
    public val attempt: Int,
    /** When the attempt's timeout passes. */
    public val deadline: Instant,
    /** For an entry of a queued job, what to work on (hub `spec/jobs.md` section 9); null otherwise. */
    public val key: String? = null,
    private val cancelled: () -> Boolean,
) {
    /** True once the attempt was cancelled. */
    public val isCancelled: Boolean get() = cancelled()

    /** Throws [JobCancelledException] when the attempt was cancelled; a long job calls it between steps. */
    public fun checkNotCancelled() {
        if (isCancelled) throw JobCancelledException("The attempt $attempt of run $runId of $jobName was cancelled.")
    }
}
