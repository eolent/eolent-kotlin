package com.eolentislabs.eolent.jobs.contracts

import java.util.UUID

/**
 * Starts a job from a module's own code, for example from an event handler (hub `spec/jobs.md` section 1, trigger
 * `code`). A `perTenant` or `boundTenant` job runs in the current tenant, a `host` job with none.
 */
public fun interface JobStarter {
    /**
     * Queues a run of [job] and returns its id.
     *
     * @throws com.eolentislabs.eolent.kernel.errors.ModuleException `409 Jobs.Runs.AlreadyRunning`: a run is in progress.
     * @throws IllegalArgumentException no installed module declares [job], or its tenancy does not fit the current tenant.
     */
    public fun start(job: String): UUID
}
