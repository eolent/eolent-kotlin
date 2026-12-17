package com.eolentislabs.eolent.kernel.persistence

import com.eolentislabs.eolent.kernel.outbox.Outbox

/**
 * Something that must happen when rows are deleted through the unit of work (hub `spec/files.md` section 4: the files of
 * a record go with it). The data layer calls every handler once per unit of work, after the work ran and before the
 * changes are saved, with the entities the work deleted, so what a handler changes is saved or rolled back with them.
 * A handler may delete more entities and add events to [outbox]; it is called again for what it deleted, until none is
 * left.
 *
 * Handlers are looked up when the first unit of work that deletes something commits, not when the unit of work is
 * made: a handler may depend on services that themselves use the unit of work.
 */
public fun interface DeletionHandler {
    /** [deleted] are the entities the work deleted, at least one. */
    public fun deleted(
        deleted: List<Any>,
        outbox: Outbox,
    )
}
