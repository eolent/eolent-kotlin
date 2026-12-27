package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManager
import jakarta.persistence.EntityManagerFactory
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * Removes the deleted rows that are older than the retention period, for good (hub `spec/soft-delete.md` section 5):
 * every [SoftDeleteTarget], in every tenant the deployment has (no tenant for an entity that is not tenant-scoped), in
 * batches of [BATCH] rows, as the system, through the same purge as a purge by hand, so the handlers run (the rows of the
 * files go) and the audit entry is `delete` with the action `purge`. A row that cannot be removed is skipped for this run;
 * [purgeExpired] tells how many were left. The tenants are the active ones (`ActiveTenantList`): the deleted rows of a
 * suspended tenant are kept until it is active again. Past [MAX_SKIPPED] stuck rows of one entity and tenant a run stops
 * and counts the rows it did not reach as left (at least one).
 */
public class SoftDeletePurger(
    private val targets: List<SoftDeleteTarget<*>>,
    private val unitOfWork: UnitOfWork,
    private val entityManagerFactory: EntityManagerFactory,
    private val em: EntityManager,
    private val operations: SoftDeleteOperations,
    private val tenants: () -> List<UUID>,
    private val retention: SoftDeleteRetention,
    private val clock: Clock,
    private val batchSize: Int = BATCH,
    private val maxSkipped: Int = MAX_SKIPPED,
) {
    private val log: System.Logger = System.getLogger(SoftDeletePurger::class.java.name)

    /** What a run did: [purged] rows removed, [left] rows that could not be. */
    public data class Result(
        val purged: Int,
        val left: Int,
    )

    /** Runs once over every target; [beforeBatch] is called before each batch (a job checks that it was not cancelled there). */
    public fun purgeExpired(beforeBatch: () -> Unit = {}): Result {
        val cutoff = clock.instant().minus(Duration.ofDays(retention.days().coerceAtLeast(0)))
        var purged = 0
        var left = 0
        for (target in targets) {
            val tenantScoped = TenantScopedEntity::class.java.isAssignableFrom(target.type)
            val scopes: List<UUID?> = if (tenantScoped) tenants() else listOf(null)
            for (tenant in scopes) {
                val result = purgeOne(target, tenant, cutoff, beforeBatch)
                purged += result.purged
                left += result.left
            }
        }
        return Result(purged, left)
    }

    private fun <T : SoftDeletable> purgeOne(
        target: SoftDeleteTarget<T>,
        tenant: UUID?,
        cutoff: java.time.Instant,
        beforeBatch: () -> Unit,
    ): Result {
        val skipped = mutableSetOf<Any>()
        var purged = 0
        while (true) {
            beforeBatch()
            val ids = inScope(tenant) { expired(target, cutoff, skipped) }
            if (ids.isEmpty()) return Result(purged, skipped.size)
            val failed = removeBatch(target, tenant, ids)
            skipped.addAll(failed)
            purged += ids.size - failed.size
            // Each pass purges rows or grows the skipped set, and the query leaves the skipped ones out, so the loop ends by itself
            // (the rows behind a batch that failed whole are still reached). Past this many stuck rows the run stops and says so.
            if (skipped.size >= maxSkipped) {
                val unreached = inScope(tenant) { expired(target, cutoff, skipped) }.isNotEmpty()
                return Result(purged, skipped.size + if (unreached) 1 else 0)
            }
        }
    }

    private fun <T : SoftDeletable> expired(
        target: SoftDeleteTarget<T>,
        cutoff: java.time.Instant,
        skipped: Set<Any>,
    ): List<Any> =
        unitOfWork.run {
            SoftDeleteViews.including(em) {
                val name = entityManagerFactory.metamodel.entity(target.type).name
                val exclude = if (skipped.isEmpty()) "" else " and e not in (:skipped)"
                val query =
                    em
                        .createQuery(
                            "select e from $name e where e.deletion.isDeleted = true and e.deletion.deletedAt < :cutoff$exclude " +
                                "order by e.deletion.deletedAt",
                            target.type,
                        ).setParameter("cutoff", cutoff)
                        .setMaxResults(batchSize)
                if (skipped.isNotEmpty()) query.setParameter("skipped", skipped.map { em.getReference(target.type, it) })
                query.resultList.map { entityManagerFactory.persistenceUnitUtil.getIdentifier(it) }
            }
        }

    // The whole batch in one unit of work; when it fails (a handler throws, a dependent row stays), each row on its own, so
    // one bad row does not hold back the others.
    private fun <T : SoftDeletable> removeBatch(
        target: SoftDeleteTarget<T>,
        tenant: UUID?,
        ids: List<Any>,
    ): List<Any> =
        try {
            inScope(tenant) { unitOfWork.run { outbox -> ids.forEach { operations.purge(target, it, outbox) } } }
            emptyList()
        } catch (
            @Suppress("TooGenericExceptionCaught") whole: RuntimeException,
        ) {
            log.log(System.Logger.Level.WARNING, "A batch of deleted ${target.entity} rows could not be purged; trying one by one.", whole)
            ids.filterNot { id ->
                try {
                    inScope(tenant) { unitOfWork.run { outbox -> operations.purge(target, id, outbox) } }
                    true
                } catch (
                    @Suppress("TooGenericExceptionCaught") one: RuntimeException,
                ) {
                    log.log(System.Logger.Level.WARNING, "A deleted ${target.entity} row could not be purged and is left.", one)
                    false
                }
            }
        }

    private fun <R> inScope(
        tenant: UUID?,
        block: () -> R,
    ): R =
        RecordScopes.runAsSystem {
            if (tenant == null) block() else TenantContext.inTenant(tenant, block)
        }

    public companion object {
        /** Rows in a batch. */
        public const val BATCH: Int = 500

        /** How many rows that cannot go one run of one entity and tenant remembers before it stops. */
        public const val MAX_SKIPPED: Int = 5000
    }
}
