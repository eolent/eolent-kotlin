package com.eolentislabs.eolent.jobs.contracts

/**
 * Adds entries to queued jobs (hub `spec/jobs.md` section 9). An entry belongs to the unit of work of the change that
 * causes it: either both are committed or neither is.
 */
public fun interface JobEntries {
    /**
     * Adds an entry of the queued job [job] in the current tenant, inside the caller's unit of work. [key] says what to
     * work on, normally the id of a record; it must not hold personal data or a secret.
     *
     * @throws IllegalArgumentException no installed module declares [job] as a queued job, or [key] is blank or longer
     * than [MAX_KEY_LENGTH].
     * @throws com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException there is no current tenant.
     * @throws IllegalStateException there is no unit of work, or the job is `boundTenant` and the tenant is not its bound one.
     */
    public fun add(
        job: String,
        key: String,
    )

    public companion object {
        /** The longest key of an entry. */
        public const val MAX_KEY_LENGTH: Int = 200
    }
}
