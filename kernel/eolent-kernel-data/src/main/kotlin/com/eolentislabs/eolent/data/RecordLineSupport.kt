package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.lines.RecordLine
import com.eolentislabs.eolent.kernel.lines.RecordWithLines
import jakarta.persistence.EntityManager
import org.hibernate.FlushMode
import org.hibernate.Hibernate
import org.hibernate.LockMode
import org.hibernate.engine.spi.EntityEntry
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.engine.spi.Status
import org.hibernate.event.service.spi.EventListenerRegistry
import org.hibernate.event.spi.AutoFlushEvent
import org.hibernate.event.spi.AutoFlushEventListener
import org.hibernate.event.spi.EventSource
import org.hibernate.event.spi.EventType
import org.hibernate.event.spi.FlushEvent
import org.hibernate.event.spi.FlushEventListener
import org.hibernate.persister.entity.AbstractEntityPersister
import org.hibernate.persister.entity.EntityPersister
import java.util.UUID

/**
 * Reading lines (hub `spec/lines.md`). Any query of a lines entity shows only the lines of records that are shown (see
 * [RecordLineFilters]); these are the two a use case needs, with the order of the lines.
 */
public object RecordLineQueries {
    /** The lines of the record [recordId] in their order. */
    public fun <L : RecordLine> of(
        entityManager: EntityManager,
        type: Class<L>,
        recordId: UUID,
    ): List<L> =
        entityManager
            .createQuery("select l from ${name(entityManager, type)} l where l.recordId = :id order by l.position, l.id", type)
            .setParameter("id", recordId)
            .resultList

    /** All lines of the records that the caller may read: of their tenant, not deleted, and theirs by record access. */
    public fun <L : RecordLine> visible(
        entityManager: EntityManager,
        type: Class<L>,
    ): List<L> {
        val record = requireNotNull(type.getAnnotation(LinesOf::class.java)) { "${type.name} has no @LinesOf." }.record.java
        return entityManager
            .createQuery(
                "select l from ${name(entityManager, type)} l " +
                    "where exists (select r.id from ${name(entityManager, record)} r where r.id = l.recordId) " +
                    "order by l.recordId, l.position, l.id",
                type,
            ).resultList
    }

    private fun name(
        entityManager: EntityManager,
        type: Class<*>,
    ): String = entityManager.metamodel.entity(type).name
}

/** The lines entities of one session factory, and what the data layer does about them when rows are saved or removed. */
internal class RecordLineModel private constructor(
    /** The line classes of each record class. */
    private val lines: Map<Class<*>, List<EntityPersister>>,
    private val records: Map<Class<*>, EntityPersister>,
) {
    /**
     * Every change of the lines is a change of their record. Before a flush, each record of an added, changed or removed
     * line is locked (its version is checked on the way) and gives itself a new version; the record is written in the same
     * flush. Two requests that write lines of one record therefore wait for each other, and the later one is refused.
     *
     * @throws IllegalStateException a line is saved whose record is not loaded, or a line moves to another record.
     */
    fun touch(session: EventSource) {
        val context = session.persistenceContextInternal
        // Collected first: locking a record below may load into the context that is being walked.
        val changed =
            context
                .reentrantSafeEntityEntries()
                .mapNotNull { (entity, entry) -> recordChangedBy(session, entity, entry) }
                .toSet()
        for (owner in changed) {
            val entry = context.getEntry(owner)
            // A new record is written with its lines; a removed one takes them with it.
            if (entry.status != Status.MANAGED || !entry.isExistsInDatabase) continue
            lock(session, owner, entry)
            (owner as RecordWithLines).linesChanged()
        }
    }

    // The record that [entity] changes, or null when it is no line or a line that does not change.
    private fun recordChangedBy(
        session: EventSource,
        entity: Any,
        entry: EntityEntry,
    ): Any? {
        val line = entity as? RecordLine ?: return null
        val record = records[line.javaClass] ?: return null
        if (!changes(session, line, entry)) return null
        // Declared nullable: Java says nothing about it, and a record that is not loaded is the case checked here.
        val loaded: Any? = session.persistenceContextInternal.getEntity(session.generateEntityKey(line.recordId, record))
        return checkNotNull(loaded) {
            "${line.javaClass.simpleName} is saved, but its record ${record.entityName.substringAfterLast('.')} is not " +
                "loaded in this persistence context. Load the record first, then add, change or remove its lines in the " +
                "same unit of work: every change of a line is a change of its record, which gets a new version."
        }
    }

    /** Removes the lines of [record], which is about to be removed for good: there is no cascade in the database. */
    fun removeLinesOf(
        session: EventSource,
        record: Any,
    ) {
        val types = lines[Hibernate.getClass(record)] ?: return
        val context = session.persistenceContextInternal
        val entry: EntityEntry? = context.getEntry(Hibernate.unproxy(record))
        if (entry == null || entry.status != Status.MANAGED) return
        // The record first, then its lines: the same order as a change of lines, so the two cannot deadlock.
        if (entry.isExistsInDatabase) lock(session, record, entry)
        // All lines of the record go, so the filters of the record (a purge takes a deleted one) do not apply to this
        // read: it is native SQL by the id of a record that was found under them. No flush from it: the listener runs
        // inside the delete, and what is pending waits for its flush.
        val mode = session.hibernateFlushMode
        session.hibernateFlushMode = FlushMode.MANUAL
        try {
            for (type in types) {
                val table = type as AbstractEntityPersister
                val column = table.getPropertyColumnNames(RECORD_ID).single()
                session
                    .createNativeQuery("select * from ${table.tableName} where $column = :id", type.mappedClass)
                    .setParameter("id", entry.id)
                    .resultList
                    .forEach(session::remove)
            }
        } finally {
            session.hibernateFlushMode = mode
        }
    }

    private fun lock(
        session: EventSource,
        record: Any,
        entry: EntityEntry,
    ) {
        if (!entry.lockMode.greaterThan(LockMode.WRITE)) session.lock(record, LockMode.PESSIMISTIC_WRITE)
    }

    private fun changes(
        session: EventSource,
        line: RecordLine,
        entry: EntityEntry,
    ): Boolean =
        when (entry.status) {
            Status.DELETED -> true
            Status.MANAGED -> !entry.isExistsInDatabase || dirty(session, line, entry)
            else -> false
        }

    private fun dirty(
        session: EventSource,
        line: RecordLine,
        entry: EntityEntry,
    ): Boolean {
        val persister = entry.persister
        // Null for a line that was loaded read only: it is never written.
        val loaded = entry.loadedState as Array<*>? ?: return false
        val current = persister.getValues(line)
        if (persister.findDirty(current, loaded, line, session) == null) return false
        val parent = persister.propertyNames.indexOf(RECORD_ID)
        check(loaded[parent] == current[parent]) {
            "${line.javaClass.simpleName} moves to another record. A line belongs to the record it was added to: remove it " +
                "there and add a new line to the other record."
        }
        return true
    }

    internal companion object {
        private const val RECORD_ID = "recordId"

        /** The lines of [factory], or null when it maps none. */
        fun of(factory: SessionFactoryImplementor): RecordLineModel? {
            val mapped = mutableMapOf<Class<*>, EntityPersister>()
            factory.mappingMetamodel.forEachEntityDescriptor { mapped[it.mappedClass] = it }
            val lines = mutableMapOf<Class<*>, MutableList<EntityPersister>>()
            val records = mutableMapOf<Class<*>, EntityPersister>()
            for ((type, persister) in mapped) {
                val of = type.getAnnotation(LinesOf::class.java)
                if (of == null) {
                    check(!RecordLine::class.java.isAssignableFrom(type)) { "${type.name} is a RecordLine without @LinesOf." }
                    continue
                }
                val record =
                    checkNotNull(mapped[of.record.java]) { "${type.name} is the lines of ${of.record.java.name}, which is not mapped." }
                check(RecordLine::class.java.isAssignableFrom(type)) { "${type.name} has @LinesOf and must implement RecordLine." }
                check(RecordWithLines::class.java.isAssignableFrom(of.record.java) && record.isVersioned) {
                    "${of.record.java.name} has lines: it implements RecordWithLines and has a @Version, which covers its lines."
                }
                check(RECORD_ID in persister.propertyNames) { "${type.name} has no mapped recordId." }
                lines.getOrPut(of.record.java) { mutableListOf() } += persister
                records[type] = record
            }
            return if (lines.isEmpty()) null else RecordLineModel(lines, records)
        }

        /** Installs the check before every flush of [factory]; null when it maps no lines. */
        fun install(factory: SessionFactoryImplementor): RecordLineModel? {
            val found = of(factory) ?: return null
            val registry = factory.serviceRegistry.getService(EventListenerRegistry::class.java)!!
            val listener = BeforeFlush(found)
            registry.getEventListenerGroup(EventType.FLUSH).prependListener(listener)
            registry.getEventListenerGroup(EventType.AUTO_FLUSH).prependListener(listener)
            return found
        }
    }

    private class BeforeFlush(
        private val lines: RecordLineModel,
    ) : FlushEventListener,
        AutoFlushEventListener {
        override fun onFlush(event: FlushEvent) = lines.touch(event.session)

        override fun onAutoFlush(event: AutoFlushEvent) = lines.touch(event.session)
    }
}
