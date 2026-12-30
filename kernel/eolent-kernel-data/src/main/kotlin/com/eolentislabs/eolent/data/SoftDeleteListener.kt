package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.persistence.VersionedRecord
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.hibernate.Hibernate
import org.hibernate.engine.spi.SessionFactoryImplementor
import org.hibernate.event.service.spi.EventListenerRegistry
import org.hibernate.event.spi.DeleteContext
import org.hibernate.event.spi.DeleteEvent
import org.hibernate.event.spi.DeleteEventListener
import org.hibernate.event.spi.EventType
import java.time.Clock
import java.time.temporal.ChronoUnit

/** How long a deleted row is kept before the purge job removes it (hub `spec/soft-delete.md` section 5), in days. */
public fun interface SoftDeleteRetention {
    /** The period; `0` means a delete removes the row at once, which leaves nothing to restore. */
    public fun days(): Long

    public companion object {
        public const val DEFAULT_DAYS: Long = 30

        /** The period when no module sets one. */
        public val DEFAULT: SoftDeleteRetention = SoftDeleteRetention { DEFAULT_DAYS }
    }
}

/**
 * Where a row really goes: only the purge, and a delete while the retention is `0`. A scope of the calling thread, read
 * at the moment `em.remove` is called. The scope is per thread, so the work that purges (`purging { em.remove(row) }`)
 * runs on the thread that opened it: a purge moved to an executor or a coroutine would find the scope gone and its delete would
 * only set the flag.
 */
public object SoftDeletePurge {
    private val PURGING = ThreadLocal<Boolean?>()

    /** True inside [purging]. */
    public val active: Boolean get() = PURGING.get() == true

    /** Runs [block] so that a delete of a soft-deletable entity removes the row (its deletion handlers run). */
    public fun <T> purging(block: () -> T): T {
        val before = PURGING.get()
        PURGING.set(true)
        try {
            return block()
        } finally {
            if (before == null) PURGING.remove() else PURGING.set(before)
        }
    }
}

/**
 * Turns the delete of a managed [SoftDeletable] into the flag (hub ADR 0039 decision 2): the values are set on the
 * entity, the flush writes an `UPDATE` and the version moves. The default listener handles everything else: an entity
 * that is not soft-deletable, a purge, a retention of `0`, and an instance that is not managed (which Hibernate refuses
 * as before). Wraps the listeners Hibernate had, so it must be installed once per session factory ([install]).
 * A row that really goes takes its lines with it, and the check of lines before a flush is installed here too
 * (see [RecordLineModel]).
 */
internal class SoftDeleteListener(
    private val delegates: List<DeleteEventListener>,
    private val retention: SoftDeleteRetention,
    private val clock: Clock,
    private val lines: RecordLineModel? = null,
) : DeleteEventListener {
    override fun onDelete(event: DeleteEvent) {
        if (soften(event)) return
        removeLines(event)
        delegates.forEach { it.onDelete(event) }
    }

    override fun onDelete(
        event: DeleteEvent,
        transientEntities: DeleteContext,
    ) {
        if (soften(event)) return
        removeLines(event)
        delegates.forEach { it.onDelete(event, transientEntities) }
    }

    // The row really goes: its lines go first.
    private fun removeLines(event: DeleteEvent) {
        lines?.removeLinesOf(event.session, event.getObject())
    }

    private fun soften(event: DeleteEvent): Boolean {
        val entity = Hibernate.unproxy(event.getObject()) as? SoftDeletable ?: return false
        if (SoftDeletePurge.active) return false
        if (!event.getSession().persistenceContextInternal.isEntryFor(entity)) return false
        if (retention.days() == 0L) return false
        val deletion = entity.deletion
        if (!deletion.isDeleted) {
            deletion.isDeleted = true
            deletion.deletedAt = clock.instant().truncatedTo(ChronoUnit.MICROS)
            deletion.deletedBy = TenantContext.currentCaller?.id
            (entity as? VersionedRecord)?.newRecordVersion()
        }
        return true
    }

    companion object {
        private val installed =
            java.util.Collections.synchronizedSet(
                java.util.Collections.newSetFromMap(java.util.WeakHashMap<Any, Boolean>()),
            )

        /** Wraps the delete listeners of [factory] once: installing again does nothing. */
        fun install(
            factory: SessionFactoryImplementor,
            retention: SoftDeleteRetention,
            clock: Clock,
        ) {
            if (!installed.add(factory)) return
            val group = factory.serviceRegistry.getService(EventListenerRegistry::class.java)!!.getEventListenerGroup(EventType.DELETE)

            @Suppress("DEPRECATION") // No other way to see the listeners that are installed, to wrap them.
            val defaults = group.listeners().toList()
            group.clearListeners()
            group.appendListener(SoftDeleteListener(defaults, retention, clock, RecordLineModel.install(factory)))
        }
    }
}

/** The marker bean of the installed [SoftDeleteListener]. */
public object SoftDeleteInstalled
