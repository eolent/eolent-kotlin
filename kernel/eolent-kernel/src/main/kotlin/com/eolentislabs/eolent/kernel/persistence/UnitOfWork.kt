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

    /**
     * Runs many ordinary units of work in one transaction that keeps all of them or none (hub `spec/import.md`). Inside
     * [work] every [run], [runSerializable] and [runRetryingConflicts] on this thread behaves as it does alone, except
     * that nothing is committed and nothing is dispatched until the batch ends. When [keep] answers true for what [work]
     * returned, everything is committed; otherwise, and when [work] fails, everything is rolled back: no record, outbox
     * message, audit entry or queued message is left and no number of a gap-free series is used up.
     *
     * [work] runs again from the start when the database ends the transaction (a deadlock, a lock wait, a lost
     * serializable race) or when a unit of work in it asks for a serializable transaction, so it must be repeatable.
     * A unit of work that cannot roll back refuses.
     */
    public fun <T> runBatch(
        keep: (T) -> Boolean,
        work: (UnitOfWorkBatch) -> T,
    ): T = throw UnsupportedOperationException("This unit of work cannot run a batch: it has no transaction to keep or to roll back.")
}

/** The items of a batch ([UnitOfWork.runBatch]). */
public interface UnitOfWorkBatch {
    /**
     * Runs one item alone, in a savepoint: when it throws, what it wrote is undone, the items before it stay, and the
     * exception reaches the caller, which may go on with the next item. Reads in [work] see the items before it.
     * Nothing that an item loaded is carried into the next.
     */
    public fun <T> item(work: () -> T): T
}

/**
 * A batch that sends no savepoint for its items: what a load of many rows writes when nothing goes wrong. The items and
 * the units of work inside it cannot be undone alone, so any failure of one, caught or not, keeps nothing of the batch.
 * The caller then writes the same rows again with [UnitOfWork.runBatch], which finds the row that fails; the work must
 * therefore be repeatable, and what it did outside the database must be registered with [BatchRollback].
 */
public interface BatchesWithoutSavepoints {
    /**
     * Runs [work] in one transaction and commits it. When [work] fails, or a unit of work or item in it failed and [work]
     * went on, everything is rolled back and this call fails. What the database checks only at the commit fails it there.
     * [committing] is called just before the commit is sent: a failure without that call committed nothing.
     */
    public fun <T> runBatchWithoutSavepoints(
        committing: () -> Unit,
        work: (UnitOfWorkBatch) -> T,
    ): T
}
