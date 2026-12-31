package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.persistence.BatchRollback
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch
import jakarta.persistence.EntityManager
import org.hibernate.SessionFactory
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.UncategorizedSQLException
import org.springframework.orm.jpa.EntityManagerHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/** One attempt of a batch: its connection, and what waits for the commit or the rollback of all of it. */
internal class OpenBatch(
    private val connection: Connection,
    val serializable: Boolean,
    /** Whether each unit of work and item is a savepoint; without it one failure loses the whole batch. */
    val savepoints: Boolean,
) {
    /** The connection as the sessions of the batch get it: only the batch ends its transaction. */
    val shared: Connection = withoutTransactionControl(connection)

    // A constraint that PostgreSQL checks only at the commit would fail the whole batch there, or nothing at all when it
    // is rolled back: it is checked at the end of the item it belongs to, and then put back for the next one. Only the
    // constraints that are deferred from the start are put back: the others stay checked by each statement.
    val checkDeferred: String by lazy {
        if (connection.metaData.databaseProductName != "PostgreSQL") return@lazy ""
        val names = connection.createStatement().use { it.executeQuery(DEFERRED).use { row -> if (row.next()) row.getString(1) else null } }
        "SET CONSTRAINTS ALL IMMEDIATE; " + names?.let { "SET CONSTRAINTS $it DEFERRED; " }.orEmpty()
    }
    val undos = mutableListOf<() -> Unit>()
    val claims = mutableListOf<JdbcIdempotencyStore.Claim>()
    var written = false
    var items = 0
    var inUnit = false

    /** Set when the transaction can no longer be kept: the database ended it, or a savepoint could not be undone. */
    var lost: Throwable? = null

    /** Without savepoints: the first failure of an item or unit of work, which the batch cannot be kept after. */
    var failed: Throwable? = null

    /** A unit of work asked for a serializable transaction: the batch starts again in one. */
    var serializableRequired = false
    private var points = 0

    fun savepoint(): String = "eolent_batch_${points++}".also { execute("SAVEPOINT $it") }

    fun execute(sql: String) {
        translated(sql) { connection.createStatement().use { it.execute(sql) } }
    }

    fun requireUsable() {
        if (serializableRequired) throw SerializableBatchRequired()
        lost?.let { throw BatchLost(it) }
    }

    /** Undoes, newest first, what was registered after the first [mark] entries. */
    fun undo(mark: Int) {
        while (undos.size > mark) undos.removeAt(undos.lastIndex)()
    }

    private fun withoutTransactionControl(target: Connection): Connection =
        Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { proxy, method, args ->
            val arguments = args.orEmpty()
            when {
                method.name in IGNORED || (method.name == "rollback" && arguments.isEmpty()) -> {
                    null
                }

                method.name == "getAutoCommit" || method.name == "isClosed" -> {
                    false
                }

                method.name == "equals" -> {
                    proxy === arguments[0]
                }

                method.name == "hashCode" -> {
                    System.identityHashCode(proxy)
                }

                else -> {
                    try {
                        method.invoke(target, *arguments)
                    } catch (failure: InvocationTargetException) {
                        throw failure.targetException
                    }
                }
            }
        } as Connection

    private companion object {
        // The constraints that are deferred from the start. A name that another table uses for a constraint that cannot be
        // deferred is left out, because SET CONSTRAINTS would refuse it, and so is a schema this user may not use.
        const val DEFERRED =
            "select string_agg(distinct format('%I.%I', n.nspname, c.conname), ', ') from pg_constraint c " +
                "join pg_namespace n on n.oid = c.connamespace where c.condeferred and has_schema_privilege(n.oid, 'USAGE') " +
                "and not exists (select 1 from pg_constraint o where o.connamespace = c.connamespace and o.conname = c.conname " +
                "and not o.condeferrable)"

        // What Spring and Hibernate do to a connection at the end of a transaction or a session: only the batch does it here.
        val IGNORED = setOf("commit", "close", "setAutoCommit", "setTransactionIsolation", "setReadOnly")
    }
}

// The batch speaks to its connection itself; its failures come out as Spring's, with the SQLException as the cause.
private fun translated(
    sql: String,
    work: () -> Unit,
) {
    try {
        work()
    } catch (failure: SQLException) {
        throw UncategorizedSQLException("batch", sql, failure)
    }
}

/** The batch cannot go on; [UnitOfWork.runBatch][com.eolentislabs.eolent.kernel.persistence.UnitOfWork.runBatch] decides what follows. */
internal class BatchLost(
    cause: Throwable,
) : IllegalStateException("The transaction of the batch cannot go on.", cause)

/** Something failed in a batch without savepoints and the work went on: nothing of it can be kept. */
internal class BatchNeedsSavepoints(
    cause: Throwable,
) : IllegalStateException("A unit of work failed inside a batch without savepoints.", cause)

/** An item of a batch asked for a serializable transaction: not an error of the item. */
internal class SerializableBatchRequired : IllegalStateException("The batch starts again in a serializable transaction.")

/**
 * The transaction of a batch and the units of work inside it. The batch holds one connection. Each unit of work and each
 * item is a savepoint on it and has a session of its own, so it commits as it would alone, and one that fails leaves
 * nothing behind: not in the database and not in a persistence context, which Hibernate cannot use after an exception.
 */
internal class BatchTransactions(
    private val dataSource: DataSource,
    transactions: PlatformTransactionManager,
    private val entityManager: EntityManager,
    private val options: UnitOfWorkOptions,
    private val idempotency: JdbcIdempotencyStore?,
    private val signal: OutboxSignal?,
) {
    private val current = ThreadLocal<OpenBatch?>()
    private val joined = TransactionTemplate(transactions)
    private val outside =
        TransactionTemplate(transactions).apply { propagationBehavior = TransactionDefinition.PROPAGATION_NOT_SUPPORTED }

    fun current(): OpenBatch? = current.get()

    /** [UnitOfWork.runBatch]: attempts until one is not ended by the database. */
    fun <T> run(
        keep: (T) -> Boolean,
        savepoints: Boolean,
        sending: () -> Unit = {},
        work: (UnitOfWorkBatch) -> T,
    ): T {
        check(current() == null && !TransactionSynchronizationManager.isActualTransactionActive()) {
            "A batch owns its transaction: it does not run inside another batch or another transaction."
        }
        val items =
            object : UnitOfWorkBatch {
                override fun <R> item(work: () -> R): R = this@BatchTransactions.item(work)
            }
        var serializable = false
        var attempt = 1
        while (true) {
            var last: OpenBatch? = null
            try {
                return once(OpenBatchKind(serializable, savepoints), keep, { work(items) }, sending) { batch, committed ->
                    last = batch
                    ended(batch, committed)
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                val cause = last?.lost ?: failure
                val lost = SqlVendor.isSerializationFailure(cause) || transactionEnded(cause)
                when {
                    last?.serializableRequired == true && !serializable -> {
                        serializable = true
                    }

                    lost && attempt < options.maxAttempts -> {
                        Thread.sleep(options.delayAfter(attempt++))
                    }

                    else -> {
                        idempotency?.discardPending()
                        if (!lost) throw failure
                        throw PlatformException(PlatformErrors.UNAVAILABLE, "The batch lost its transaction in every attempt.", cause)
                    }
                }
            }
        }
    }

    private fun ended(
        batch: OpenBatch,
        committed: Boolean,
    ) {
        if (!committed) {
            idempotency?.restore(batch.claims)
            return
        }
        idempotency?.saved(batch.claims)
        if (batch.written) signal?.notifyWritten()
    }

    private fun <R> item(work: () -> R): R {
        val batch = checkNotNull(current()) { "The batch of this item has ended, or it belongs to another thread." }
        batch.items++
        try {
            return nested(batch, work)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            throw UniqueViolations.read(failure) ?: failure
        } finally {
            batch.items--
        }
    }

    /** Runs [work] on a new connection and commits when [keep] says so, else rolls back. */
    private fun <T> once(
        kind: OpenBatchKind,
        keep: (T) -> Boolean,
        work: () -> T,
        sending: () -> Unit,
        ended: (OpenBatch, committed: Boolean) -> Unit,
    ): T =
        dataSource.connection.use { connection ->
            val autoCommit = connection.autoCommit
            val isolation = connection.transactionIsolation
            connection.autoCommit = false
            if (kind.serializable) connection.transactionIsolation = Connection.TRANSACTION_SERIALIZABLE
            val batch = OpenBatch(connection, kind.serializable, kind.savepoints)
            current.set(batch)
            var committing = false
            var committed = false
            try {
                // Its release before the commit proves that the transaction is still the one that began: MySQL ends a
                // whole transaction on a deadlock and starts another with the next statement.
                val start = batch.savepoint()
                val result = BatchRollback.collecting(batch.undos) { work() }
                batch.requireUsable()
                batch.failed?.let { throw BatchNeedsSavepoints(it) }
                if (keep(result)) {
                    batch.execute("RELEASE SAVEPOINT $start")
                    sending()
                    committing = true
                    try {
                        translated("COMMIT") { connection.commit() }
                    } catch (failure: UncategorizedSQLException) {
                        committing = !SqlVendor.isRefusedCommit(failure)
                        throw failure
                    }
                    committed = true
                }
                result
            } finally {
                current.remove()
                if (!committed) {
                    quietly { connection.rollback() }
                    // Not after a commit that may have happened: what it saved must then stay.
                    if (!committing) batch.undo(0)
                }
                ended(batch, committed)
                quietly {
                    connection.transactionIsolation = isolation
                    connection.autoCommit = autoCommit
                }
            }
        }

    /** Runs [work] in a savepoint of [batch], in a transaction of Spring on a session of its own. */
    fun <T> nested(
        batch: OpenBatch,
        work: () -> T,
    ): T {
        batch.requireUsable()
        if (!batch.savepoints) return unguarded(batch, work)
        val point = batch.savepoint()
        val mark = batch.undos.size
        var done = false
        try {
            val result = onItsOwnSession(batch, work)
            batch.execute(closing(batch, point))
            done = true
            return result
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Throwable,
        ) {
            if (SqlVendor.isSerializationFailure(failure) || transactionEnded(failure)) batch.lost = failure
            throw failure
        } finally {
            if (!done) rollBack(batch, point, mark)
        }
    }

    // Nothing here can be undone alone: a failure is remembered, so that work which goes on after it keeps nothing.
    private fun <T> unguarded(
        batch: OpenBatch,
        work: () -> T,
    ): T =
        try {
            onItsOwnSession(batch, work)
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Throwable,
        ) {
            if (SqlVendor.isSerializationFailure(failure) || transactionEnded(failure)) batch.lost = failure
            if (batch.failed == null) batch.failed = failure
            throw failure
        }

    private fun rollBack(
        batch: OpenBatch,
        point: String,
        mark: Int,
    ) {
        try {
            batch.execute("ROLLBACK TO SAVEPOINT $point")
            batch.execute("RELEASE SAVEPOINT $point")
        } catch (failure: DataAccessException) {
            if (batch.lost == null) batch.lost = failure
        }
        batch.undo(mark)
    }

    // Spring's transaction on a session of its own, bound as the open-session-in-view filter binds one: the shared entity
    // manager and the repositories use it, and its JDBC connection is the batch's. What the caller has is suspended first.
    private fun <T> onItsOwnSession(
        batch: OpenBatch,
        work: () -> T,
    ): T {
        val result =
            outside.execute {
                val factory = entityManager.entityManagerFactory
                val session =
                    factory
                        .unwrap(SessionFactory::class.java)
                        .withOptions()
                        .connection(batch.shared)
                        .openSession()
                val previous = TransactionSynchronizationManager.unbindResourceIfPossible(factory)
                TransactionSynchronizationManager.bindResource(factory, EntityManagerHolder(session))
                try {
                    joined.execute { Box(work()) }
                } finally {
                    TransactionSynchronizationManager.unbindResourceIfPossible(factory)
                    previous?.let { TransactionSynchronizationManager.bindResource(factory, it) }
                    session.close()
                }
            }
        return checkNotNull(result).value
    }

    // One round trip for all the statements: an import closes two savepoints per row.
    private fun closing(
        batch: OpenBatch,
        point: String,
    ): String = "${batch.checkDeferred}RELEASE SAVEPOINT $point"

    private fun quietly(work: () -> Unit) {
        try {
            work()
        } catch (failure: SQLException) {
            LOG.log(System.Logger.Level.WARNING, "The connection of a batch could not be reset", failure)
        }
    }

    private class OpenBatchKind(
        val serializable: Boolean,
        val savepoints: Boolean,
    )

    private class Box<T>(
        val value: T,
    )

    companion object {
        private val LOG = System.getLogger(BatchTransactions::class.java.name)
        private const val MYSQL_NO_SAVEPOINT = 1305
        private const val POSTGRES_NO_SAVEPOINT = "3B001"

        /** A savepoint of the batch is gone: the transaction it belonged to has ended. */
        fun transactionEnded(failure: Throwable): Boolean =
            generateSequence(failure) { it.cause }.filterIsInstance<SQLException>().any {
                it.sqlState == POSTGRES_NO_SAVEPOINT || it.errorCode == MYSQL_NO_SAVEPOINT
            }
    }
}
