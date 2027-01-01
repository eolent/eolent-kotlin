package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.Confirmations
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.idempotency.IdempotencyConflictException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.numbering.RequiresNumber
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.outbox.OutboxMessage
import com.eolentislabs.eolent.kernel.persistence.BatchesWithoutSavepoints
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.persistence.EntityManager
import jakarta.persistence.OptimisticLockException
import org.hibernate.StaleStateException
import org.hibernate.engine.spi.SessionImplementor
import org.springframework.orm.ObjectOptimisticLockingFailureException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.util.concurrent.ThreadLocalRandom
import javax.sql.DataSource

private val DEFAULT_INITIAL_DELAY: Duration = Duration.ofMillis(20)
private val DEFAULT_MAX_DELAY: Duration = Duration.ofMillis(500)

/** How [JpaUnitOfWork] repeats an attempt that lost a race. */
public data class UnitOfWorkOptions(
    /**
     * The most attempts, the first included, of [UnitOfWork.runSerializable] and [UnitOfWork.runRetryingConflicts].
     * Each lost attempt means another writer committed in between, so a row with at most N overlapping writers needs at
     * most N attempts; more is contention the caller sees.
     */
    val maxAttempts: Int = 8,
    /** The wait after the first lost attempt; it doubles with every further one, up to [maxDelay], with jitter. */
    val initialDelay: Duration = DEFAULT_INITIAL_DELAY,
    /** The longest wait between two attempts, before jitter. */
    val maxDelay: Duration = DEFAULT_MAX_DELAY,
) {
    init {
        require(maxAttempts >= 1) { "At least one attempt." }
        require(!initialDelay.isNegative && maxDelay >= initialDelay) { "The delays are not negative, initial <= max." }
    }
}

/**
 * The [UnitOfWork] on JPA and JDBC (hub `spec/events.md` section 5): the changes of a use case and the events it publishes are committed
 * in one transaction, so both exist or neither does, and the events are delivered after the commit.
 *
 * The work gets the [Outbox] of the attempt; it loads, changes and saves through JPA (Spring Data repositories join the
 * transaction). Before the commit the changes are flushed, the events recorded with
 * [Outbox.publishAfterNumbering] are built, and every event becomes a row of `eolent_outbox` in the same transaction.
 * Failures come out typed: [ConcurrencyConflictException] for a lost race (a stale version, a row deleted meanwhile, a
 * serializable transaction that lost), [com.eolentislabs.eolent.kernel.persistence.UniqueViolationException] for a
 * unique index, and [TenantRequiredException] for tenant-scoped data touched with no tenant.
 *
 * A unit of work begins its own transaction: it refuses to run inside one, where its commit would not be its own. The
 * transaction runs in the tenant of the scope that calls it (Hibernate takes the tenant when the session opens). Inside
 * a batch ([runBatch]) a unit of work is a savepoint of the batch's transaction with a session of its own.
 */
@Suppress("TooManyFunctions") // the operations of two ports
public class JpaUnitOfWork(
    transactions: PlatformTransactionManager,
    private val entityManager: EntityManager,
    private val table: OutboxTable,
    private val outboxes: () -> Outbox,
    private val clock: Clock,
    private val signal: OutboxSignal? = null,
    private val options: UnitOfWorkOptions = UnitOfWorkOptions(),
    /** Gives numbers to the entities that wait for one ([RequiresNumber]); null when the application numbers nothing. */
    private val sequences: JdbcSequences? = null,
    /** Saves the claim of the request's `Idempotency-Key` with the work; null when there is no such store. */
    private val idempotency: JdbcIdempotencyStore? = null,
    /** The handlers of deleted entities, looked up when an attempt first deletes something (they may depend on the unit of work). */
    private val deletionHandlers: () -> List<DeletionHandler> = { emptyList() },
    /** The data source of the transaction manager, for [runBatch]; without it a batch is refused. */
    dataSource: DataSource? = null,
) : UnitOfWork,
    BatchesWithoutSavepoints {
    private val batches = dataSource?.let { BatchTransactions(it, transactions, entityManager, options, idempotency, signal) }
    private val readCommitted = TransactionTemplate(transactions)
    private val serializable =
        TransactionTemplate(transactions).apply { isolationLevel = TransactionDefinition.ISOLATION_SERIALIZABLE }

    /** Runs [work] once and commits it with its events, at the database's default isolation. */
    override fun <T> run(work: (Outbox) -> T): T =
        try {
            attempt(readCommitted, work)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            discardClaims()
            throw failure
        }

    /**
     * Runs [work] in a serializable transaction, and again from the start when the database reports that it lost against
     * a concurrent one (PostgreSQL `40001` or deadlock `40P01`, MySQL deadlock `1213` or lock wait timeout `1205`), up to
     * [UnitOfWorkOptions.maxAttempts] times. The work must be repeatable: it loads what it needs in every attempt. When the
     * attempts are used up it throws [ConcurrencyConflictException].
     */
    override fun <T> runSerializable(work: (Outbox) -> T): T {
        val batch = batches?.current()
        if (batch != null && !batch.serializable) {
            batch.serializableRequired = true
            throw SerializableBatchRequired()
        }
        return repeating(
            lost = { it is ConcurrencyConflictException && it.cause?.let(SqlVendor::isSerializationFailure) == true },
            exhausted = { it },
        ) { attempt(serializable, work) }
    }

    /**
     * For an operation without a precondition (last write wins): runs [work] as [run] does, and again from a fresh read
     * after every [ConcurrencyConflictException], up to [UnitOfWorkOptions.maxAttempts] times; then `503
     * Eolent.Unavailable`, because a `412` is not an answer the operation's contract has. A stale `If-Match` checked by
     * the work itself (`Versions.requireIfMatch`) is not a lost race and ends the call at once. A
     * [ConcurrencyConflictException] the work throws itself is a lost race too, and is repeated.
     */
    override fun <T> runRetryingConflicts(work: (Outbox) -> T): T =
        repeating(
            lost = { it is ConcurrencyConflictException },
            exhausted = { PlatformException(PlatformErrors.UNAVAILABLE, "The change lost a race in every attempt.", it) },
        ) { attempt(readCommitted, work) }

    private fun <T> repeating(
        lost: (RuntimeException) -> Boolean,
        exhausted: (RuntimeException) -> RuntimeException,
        once: () -> T,
    ): T {
        var attempt = 1
        while (true) {
            try {
                return once()
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                // Only the failures `lost` names are repeated; every other one goes on unchanged, and the request's
                // claim of an idempotency key is not saved any more.
                // A batch that lost its transaction is repeated as a whole, not the unit of work inside it.
                if (!lost(failure) || attempt >= options.maxAttempts || batches?.current()?.lost != null) {
                    discardClaims()
                    throw if (lost(failure)) exhausted(failure) else failure
                }
                Thread.sleep(options.delayAfter(attempt))
                attempt++
            }
        }
    }

    // Inside a batch a failed item or unit of work does not end the request: its claim waits for the batch.
    private fun discardClaims() {
        if (batches?.current() == null) idempotency?.discardPending()
    }

    override fun <T> runBatch(
        keep: (T) -> Boolean,
        work: (UnitOfWorkBatch) -> T,
    ): T =
        // Nothing is confirmed in bulk (hub spec/warnings.md section 6): in a batch a warning is an error.
        Confirmations.without { batches?.run(keep, savepoints = true, work = work) ?: super.runBatch(keep, work) }

    override fun <T> runBatchWithoutSavepoints(
        committing: () -> Unit,
        work: (UnitOfWorkBatch) -> T,
    ): T =
        Confirmations.without {
            batches?.run({ true }, savepoints = false, committing, work) ?: super.runBatch({ true }, work)
        }

    private fun <T> attempt(
        template: TransactionTemplate,
        work: (Outbox) -> T,
    ): T {
        val batch = batches?.current()
        check(if (batch == null) !TransactionSynchronizationManager.isActualTransactionActive() else !batch.inUnit) {
            "A unit of work begins its own transaction; it cannot run inside another one, where its commit would not be its own."
        }
        val outbox = outboxes()
        // A repeated attempt asks its rules again; inside a batch nothing was passed.
        if (batch == null) Confirmations.forget()
        installRecorder()
        val flushedDeletes = DeletionRecorder.start()
        var written = false
        var claims = emptyList<JdbcIdempotencyStore.Claim>()
        batch?.inUnit = true
        ImportedWrites.start()
        var workDone = false
        try {
            val body = {
                val result = work(outbox)
                handleDeletions(outbox, flushedDeletes)
                number()
                // The changes first: a lost race or a unique violation shows here, and the numbers of the save exist
                // before the deferred events are built.
                entityManager.flush()
                val now = clock.instant()
                val messages =
                    outbox.pending.map { OutboxMessage.of(it, now) } + outbox.deferred.map { OutboxMessage.of(it.build(), now) }
                table.insert(messages)
                written = messages.isNotEmpty()
                // Last, so the request that loses the race for its key waits here for the winner's commit, and its
                // whole work is rolled back with the refused claim.
                // Inside an item of a batch they wait: the claim belongs to the request, not to one item.
                claims = if (batch == null || batch.items == 0) idempotency?.saveClaims().orEmpty() else emptyList()
                workDone = true
                Box(result)
            }
            if (batch == null) {
                val result = template.execute { body() }
                idempotency?.saved(claims)
                if (written) signal?.notifyWritten()
                return checkNotNull(result).value
            }
            // The commit, the claims and the signal belong to the batch.
            val result = checkNotNull(batches).nested(batch, body)
            batch.claims += claims
            batch.written = batch.written || written
            return result.value
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            // The claims were rolled back with the commit: a repeated attempt saves them again.
            if (claims.isNotEmpty()) idempotency?.restore(claims)
            // Every failure goes on, typed where the data layer knows what it means.
            throw typed(failure, serializableAttempt = template === serializable, atCommit = workDone)
        } finally {
            DeletionRecorder.stop()
            outbox.clear()
            batch?.inUnit = false
        }
    }

    // Once per session factory: the listener that sees deletes a flush executes before the unit of work looks for them.
    private fun installRecorder() {
        DeletionRecorder.install(entityManager.entityManagerFactory.unwrap(org.hibernate.engine.spi.SessionFactoryImplementor::class.java))
    }

    // The entities this attempt deleted go to the handlers (the files of a record are removed with it): the ones still marked
    // deleted in the persistence context and the ones whose delete a flush already executed (DeletionRecorder). A handler
    // may delete more, so both are read again until nothing new is left; each entity is handed over once.
    private fun handleDeletions(
        outbox: Outbox,
        flushed: List<Any>,
    ) {
        val handlers = deletionHandlers()
        if (handlers.isEmpty()) return
        val session = entityManager.unwrap(SessionImplementor::class.java)
        val handled = java.util.IdentityHashMap<Any, Boolean>()
        while (true) {
            val deleted =
                (
                    flushed.toList() +
                        session.persistenceContextInternal
                            .reentrantSafeEntityEntries()
                            .filter { it.value.status == org.hibernate.engine.spi.Status.DELETED }
                            .map { it.key }
                ).filter { it !in handled }.distinct()
            if (deleted.isEmpty()) return
            deleted.forEach { handled[it] = true }
            handlers.forEach { it.deleted(deleted, outbox) }
        }
    }

    // TransactionTemplate.execute returns a nullable value; the box keeps a null result of the work apart from that.
    private class Box<T>(
        val value: T,
    )

    // Every entity that waits for a number gets the next counter of its sequence, in this transaction. The sequences are
    // locked in the order of their keys, so two saves that number from the same two series cannot deadlock.
    private fun number() {
        val session = entityManager.unwrap(SessionImplementor::class.java)
        val managed: Collection<Any> = session.persistenceContextInternal.entitiesByKey.values
        val waiting = managed.filterIsInstance<RequiresNumber>().filter { it.numberSequenceKey != null }
        if (waiting.isEmpty()) return
        check(!LoadScope.isActive) {
            "A load assigns no number: a create takes the number of an old record from its row (hub spec/load.md section 9.5)."
        }
        val counters = checkNotNull(sequences) { "An entity waits for a number, but the application has no sequences (JdbcSequences)." }
        for (entity in waiting.sortedBy { it.numberSequenceKey }) entity.assignNumber(counters.next(checkNotNull(entity.numberSequenceKey)))
    }

    private fun typed(
        failure: RuntimeException,
        serializableAttempt: Boolean,
        atCommit: Boolean,
    ): RuntimeException {
        val causes = generateSequence<Throwable>(failure) { it.cause }.toList()
        causes.firstOrNull { it is IdempotencyConflictException }?.let { return it as IdempotencyConflictException }
        causes.firstOrNull { it is TenantRequiredException }?.let { return it as TenantRequiredException }
        if (causes.any { it is ConcurrencyConflictException }) return failure
        UniqueViolations.read(failure)?.let { return it }
        DatabaseRefusals.read(failure, entityManager.entityManagerFactory, atCommit, ImportedWrites.happened())?.let { return it }
        val stale =
            causes.any {
                it is OptimisticLockException || it is StaleStateException || it is ObjectOptimisticLockingFailureException
            }
        if (stale) return ConcurrencyConflictException("A row changed or was deleted after it was read.", failure)
        if (SqlVendor.isSerializationFailure(failure)) {
            // Only a serializable attempt loses a race this way (and runSerializable repeats it). At the default isolation a
            // deadlock or a lock wait timeout is no precondition of the request: it is transient, so 503 asks the client
            // to try again, never 412.
            if (serializableAttempt) return ConcurrencyConflictException("The transaction lost against a concurrent one.", failure)
            return PlatformException(PlatformErrors.UNAVAILABLE, "The database ended the transaction to break a lock wait.", failure)
        }
        return failure
    }
}

private const val MAX_DOUBLINGS = 20
private const val HALF = 0.5

// Exponential, capped, and jittered between half and all of the step, so writers that lost together do not collide again.
internal fun UnitOfWorkOptions.delayAfter(attempt: Int): Long {
    val step = initialDelay.toMillis() shl (attempt - 1).coerceAtMost(MAX_DOUBLINGS)
    val capped = step.coerceAtMost(maxDelay.toMillis())
    return (capped * ThreadLocalRandom.current().nextDouble(HALF, 1.0)).toLong()
}
