package com.eolentislabs.eolent.kernel.loading

import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.io.InputStream
import java.util.UUID

/**
 * The silence of a load of old data (hub `spec/load.md` section 6). While a scope is open on the current thread, a unit
 * of work saves no event, no mail and no job run is queued, and a create takes its identifiers from the load. Only the
 * load library (`eolent-kernel-load`) opens one; it refuses to open while a caller is set, which is what a request has.
 * A module that sends or queues something outside its unit of work asks [isActive] and does nothing when it is true.
 */
public class LoadScope private constructor() {
    /** The record of the item being written; null between items. */
    public var recordId: UUID? = null
        private set

    /** Whether the writes of the item keep their ordinary audit entry (an overwrite, a delete; section 7.1). */
    public var audited: Boolean = false

    /** What a save of this item said of the record [recordId], or null while none did. */
    public var saved: SavedRecord? = null
        private set

    private var further: ((Int) -> UUID)? = null
    private var used = 0
    private val changes = LinkedHashMap<UUID, RecordChange>()

    /**
     * The versions of the records that existed already and that this item changed: before its first save and after its
     * last. The load map follows these writes (section 9.1).
     */
    public val changed: Map<UUID, RecordChange> get() = changes

    /** Notes that the record [id] went from the version [from] to [to]. */
    public fun change(
        id: UUID,
        from: String,
        to: String,
    ) {
        changes[id] = RecordChange(changes[id]?.from ?: from, to)
        saved?.let { if (id == recordId) saved = SavedRecord(it.type, to, it.unowned) }
    }

    /** Notes the insert of the record [id], so that the load need not read it back. Another record is ignored. */
    public fun inserted(
        id: UUID,
        record: SavedRecord,
    ) {
        if (id == recordId) saved = record
    }

    /**
     * Runs one item: the identifiers asked for in [block] are the record's own [recordId] first, then [further] ones,
     * counted from 1. A record that exists already keeps its id, so with [exists] every identifier is a further one.
     */
    public fun <T> item(
        recordId: UUID,
        exists: Boolean = false,
        further: (Int) -> UUID,
        block: () -> T,
    ): T {
        this.recordId = recordId
        this.further = further
        used = if (exists) 1 else 0
        audited = false
        changes.clear()
        saved = null
        try {
            return block()
        } finally {
            this.recordId = null
            this.further = null
            audited = false
        }
    }

    /** The next identifier of the item, or null outside one. */
    public fun nextId(): UUID? {
        val id = recordId ?: return null
        return if (used++ == 0) id else checkNotNull(further).invoke(used - 1)
    }

    public companion object {
        private val CURRENT: ScopedValue<LoadScope> = ScopedValue.newInstance()
        private val OUTSIDE: ScopedValue<Boolean> = ScopedValue.newInstance()

        /** The scope of this thread, or null outside a load. */
        public val current: LoadScope? get() = if (CURRENT.isBound) CURRENT.get() else null

        /** Whether this thread runs inside a load. */
        public val isActive: Boolean get() = CURRENT.isBound

        /** Runs [block] in a new scope. */
        public fun <T> run(block: (LoadScope) -> T): T {
            check(!CURRENT.isBound) { "A load scope is already open." }
            check(TenantContext.currentCaller == null) {
                "A load does not run for a caller: it is not part of a request (spec/load.md section 2)."
            }
            val scope = LoadScope()
            return ScopedValue.where(CURRENT, scope).call<T, RuntimeException> { block(scope) }
        }

        /**
         * Runs [block] so that the identifiers it asks for are ordinary ones: the ids of events and audit entries are not
         * those of the record being loaded.
         */
        public fun <T> ordinaryIds(block: () -> T): T = ScopedValue.where(OUTSIDE, true).call<T, RuntimeException> { block() }

        /** The next identifier a load gives, or null when the generator is to make its own. */
        public fun nextRecordId(): UUID? = if (OUTSIDE.isBound) null else current?.nextId()
    }
}

/** A record that a load's create saved: its entity class, the value of its `@Version`, and whether it has no owner. */
public data class SavedRecord(
    val type: Class<*>,
    val version: String?,
    val unowned: Boolean,
)

/** A record's version before and after a load's writes. */
public data class RecordChange(
    val from: String,
    val to: String,
)

/** A value or a record of one old row that cannot be stored: the row is rejected with [code] and the run goes on. */
public class LoadRowException(
    public val code: String,
    public val field: String? = null,
) : RuntimeException(code)

/**
 * What a module calls when it erases a record that a load may have written (hub `spec/load.md` section 9.3). The data
 * layer implements it.
 */
public interface LoadErasure {
    /**
     * Records that the old records the record of [entity] (`Module.Entity`) was loaded from are never loaded again, and
     * removes their map rows and the record's marks. Call it in the unit of work that erases the record.
     */
    public fun forget(
        entity: String,
        recordId: UUID,
    )
}

/**
 * What a load uses to add an old file to a loaded record (hub `spec/load.md` section 11.2). The files module implements
 * it; the kernel references no module.
 */
public interface LoadFileAdder {
    /** Whether the records of [entity] (`Module.Entity`) were registered to hold files. */
    public fun takes(entity: String): Boolean

    /**
     * Adds a file to a record in the unit of work that runs [outbox], with the rules of the files module for names,
     * types, sizes and scanning, and returns the id of the file. A refusal is an
     * [com.eolentislabs.eolent.kernel.errors.EolentException] with a status of 4xx.
     */
    public fun add(
        entity: String,
        recordId: UUID,
        name: String,
        content: InputStream,
        outbox: Outbox,
    ): UUID
}

/** Marks an application as a load program. A web application that finds it does not start (hub `spec/load.md` section 2). */
public class LoadProgramMarker
