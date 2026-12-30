package com.eolentislabs.eolent.data

import jakarta.persistence.EntityManager
import jakarta.persistence.LockModeType
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.persister.entity.AbstractEntityPersister

/**
 * Marks the attribute that holds the identifier the API uses for a row of a table of another application (`eolent_id`,
 * hub ADR 0018). The database gives it and nothing writes it: map it with `insertable = false, updatable = false` and
 * `@Generated`, so that Hibernate reads it after an insert. The table's own key stays the `@Id` and stays inside the
 * application. The readiness check finds rows without an identifier.
 */
@Target(AnnotationTarget.FIELD)
@Retention(AnnotationRetention.RUNTIME)
public annotation class ImportedIdentifier

/** One row of a record to lock: the class of its table and the value of that table's key. */
public data class ImportedRow(
    val entity: Class<*>,
    val key: Any,
)

/**
 * The locks of a change to a record that lives in the tables of another application (hub ADR 0018, decision 13). The other
 * application writes without asking, so the version that the request names is compared while the rows are locked: lock
 * every row, the root first and the parts in a fixed order; compare the version of the rows this returns; then write; all
 * in one transaction.
 */
public object ImportedRows {
    /**
     * Locks [rows] in their order until the transaction ends and returns the entities as they are under the locks, null
     * for a row that is not there. Compare these: on MySQL a plain read in the same transaction can still give the state
     * from before another application's commit. The returned entities are new instances: lock first, then change these;
     * an instance read before is detached, and a change made to it is not written.
     *
     * A missing row locks nothing on PostgreSQL (the lock of its root holds back an insert that refers to it); MySQL locks
     * the gap of the missing key.
     */
    public fun lock(
        entityManager: EntityManager,
        rows: List<ImportedRow>,
    ): List<Any?> {
        check(entityManager.isJoinedToTransaction) {
            "Rows are locked until the transaction ends: begin one before lock, or the locks are gone when it returns."
        }
        val factory = entityManager.entityManagerFactory.unwrap(SessionFactoryImplementor::class.java)
        return rows.map { row ->
            val table = factory.mappingMetamodel.getEntityDescriptor(row.entity) as AbstractEntityPersister
            val column = requireNotNull(table.identifierColumnNames.singleOrNull()) { "${row.entity.simpleName} has no key of one column." }
            // FOR UPDATE, not the weaker lock JPA takes on PostgreSQL: it also holds back an insert that refers to the row.
            // The names come from the mapping; the key is a parameter.
            entityManager
                .createNativeQuery("select 1 from ${table.tableName} where $column = ?1 for update")
                .setParameter(1, row.key)
                .resultList
            // Out of the context first: Hibernate locks a managed entity and then reads it with a plain statement, which on
            // MySQL gives the transaction's old state. A find of one it does not have is one locking read.
            entityManager.find(row.entity, row.key)?.let(entityManager::detach)
            entityManager.find(row.entity, row.key, LockModeType.PESSIMISTIC_WRITE)
        }
    }
}
