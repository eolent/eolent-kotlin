package com.eolentislabs.eolent.kernel.persistence

import com.eolentislabs.eolent.kernel.outbox.Outbox

/**
 * The unit of work (hub `spec/events.md` section 5): the changes of a use case and the events it publishes are committed
 * in one transaction, so both exist or neither does. A module's application layer depends on this port; the data layer
 * implements it (`eolent-kernel-data`). Each call begins its own transaction, in the tenant of the calling scope.
 *
 * Failures come out typed: [ConcurrencyConflictException] for a lost race, [UniqueViolationException] for a unique
 * index, and [com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException] for tenant-scoped data with no tenant.
 */
public interface UnitOfWork {
    /** Runs [work] once and commits it with its events. */
    public fun <T> run(work: (Outbox) -> T): T

    /**
     * Runs [work] in a serializable transaction, and again from the start when the database reports that it lost against
     * a concurrent one; [ConcurrencyConflictException] when the attempts are used up. The work must be repeatable.
     */
    public fun <T> runSerializable(work: (Outbox) -> T): T

    /**
     * For an operation without a precondition (last write wins): runs [work], and again from a fresh read after every
     * [ConcurrencyConflictException]; `503 Eolent.Unavailable` when the contention does not end.
     */
    public fun <T> runRetryingConflicts(work: (Outbox) -> T): T
}
