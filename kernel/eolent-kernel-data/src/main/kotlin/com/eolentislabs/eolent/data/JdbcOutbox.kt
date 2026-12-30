package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.AuditEntryFactory
import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.outbox.OutboxMessage
import com.eolentislabs.eolent.kernel.outbox.OutboxStore
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * The `eolent_outbox` table (hub `spec/events.md` section 5), one row per event, written in the transaction of the change
 * that caused it. The table is not tenant-scoped (the dispatcher runs with no tenant); each row carries the tenant of its
 * event. Plain JDBC on the transaction's own connection, so a row joins whatever transaction is active.
 */
public class OutboxTable(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) {
    /** Inserts [messages], due at once, in the active transaction (or on their own when there is none). */
    public fun insert(messages: List<OutboxMessage>) {
        // A load sends nothing (hub spec/load.md section 6). Only the ordinary audit entry of an overwrite or a delete
        // is kept, which is the one kind of event such an item asks for.
        val load = LoadScope.current
        val kept = if (load == null) messages else messages.filter { load.audited && it.type in AUDIT_EVENTS }
        for (message in kept) {
            jdbc
                .sql(
                    "insert into eolent_outbox (id, type, tenant_id, json, created_at, due_at, attempts, dead) " +
                        "values (?, ?, ?, ?, ?, ?, 0, ?)",
                ).args(
                    vendor.uuid(message.id),
                    message.type,
                    vendor.uuid(message.tenantId),
                    message.json,
                    vendor.instant(message.createdAt),
                    vendor.instant(message.createdAt),
                    false,
                ).update()
        }
    }
}

private val AUDIT_EVENTS = setOf(AuditEntryFactory.ENTRY_EVENT, AuditEntryFactory.HOST_ENTRY_EVENT)

/** The dispatcher's [OutboxStore] over `eolent_outbox`. Each call is a statement of its own. */
public class JdbcOutboxStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : OutboxStore {
    override fun due(
        batchSize: Int,
        now: Instant,
    ): List<OutboxMessage> =
        jdbc
            .sql(
                "select id, type, tenant_id, json, created_at, attempts from eolent_outbox " +
                    "where dead = ? and delivered_at is null and due_at <= ? order by due_at, id limit ?",
            ).args(false, vendor.instant(now), batchSize)
            .query { rs, _ ->
                OutboxMessage(
                    id = checkNotNull(vendor.uuid(rs, "id")),
                    type = rs.getString("type"),
                    tenantId = vendor.uuid(rs, "tenant_id"),
                    json = rs.getString("json"),
                    createdAt = checkNotNull(vendor.instant(rs, "created_at")),
                    attempts = rs.getInt("attempts"),
                )
            }.list()

    override fun markDelivered(
        id: UUID,
        at: Instant,
    ) {
        jdbc
            .sql(
                "update eolent_outbox set delivered_at = ?, last_error = null where id = ?",
            ).args(vendor.instant(at), vendor.uuid(id))
            .update()
    }

    override fun markFailed(
        id: UUID,
        attempts: Int,
        reason: String,
        retryAt: Instant,
        dead: Boolean,
    ) {
        jdbc
            .sql("update eolent_outbox set attempts = ?, last_error = ?, due_at = ?, dead = ? where id = ?")
            .args(attempts, reason.take(MAX_ERROR), vendor.instant(retryAt), dead, vendor.uuid(id))
            .update()
    }

    override fun pruneDelivered(
        deliveredBefore: Instant,
        batchSize: Int,
    ): Int {
        val sql =
            when (vendor) {
                // MySQL has no LIMIT in a subquery of IN, but orders and limits a DELETE itself.
                SqlVendor.MYSQL -> {
                    "delete from eolent_outbox where delivered_at is not null and delivered_at < ? and dead = ? " +
                        "order by delivered_at limit ?"
                }

                SqlVendor.POSTGRESQL -> {
                    "delete from eolent_outbox where id in (select id from eolent_outbox where delivered_at is not null " +
                        "and delivered_at < ? and dead = ? order by delivered_at limit ?)"
                }
            }
        return jdbc.sql(sql).args(vendor.instant(deliveredBefore), false, batchSize).update()
    }

    private companion object {
        const val MAX_ERROR = 2000
    }
}

/**
 * Writes events in a transaction of their own, apart from any unit of work: an audit entry that has no change to commit
 * with (a denied attempt, a tenant switch) is saved even when the request's own transaction rolls back. Called while a
 * transaction is open, it needs a second connection of the pool for its own, so a pool of one connection would wait.
 */
public class JdbcOutboxWriter(
    transactions: PlatformTransactionManager,
    private val table: OutboxTable,
    private val clock: Clock,
    private val signal: OutboxSignal? = null,
) : OutboxWriter {
    private val separate =
        TransactionTemplate(transactions).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }

    override fun write(envelopes: List<EventEnvelope>) {
        if (envelopes.isEmpty()) return
        val now = clock.instant()
        separate.executeWithoutResult { table.insert(envelopes.map { OutboxMessage.of(it, now) }) }
        signal?.notifyWritten()
    }
}

/** Wakes the dispatch loop when a commit wrote events, so they are delivered without waiting for the next poll. */
public class OutboxSignal {
    private val written = Semaphore(0)

    /** Events were committed. */
    public fun notifyWritten() {
        // One permit is enough to wake the loop; more would only make it run empty rounds.
        if (written.availablePermits() == 0) written.release()
    }

    /** Waits until events are written or [millis] pass; true when woken by a write. */
    public fun await(millis: Long): Boolean {
        val woken = written.tryAcquire(millis, TimeUnit.MILLISECONDS)
        written.drainPermits()
        return woken
    }
}

// JdbcClient's vararg takes no nulls from Kotlin; its list form does, and a null binds SQL NULL.
internal fun JdbcClient.StatementSpec.args(vararg values: Any?): JdbcClient.StatementSpec = params(values.toList())
