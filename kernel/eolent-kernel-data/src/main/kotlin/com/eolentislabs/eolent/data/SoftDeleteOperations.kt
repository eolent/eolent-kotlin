package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.lines.RecordWithLines
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.VersionedRecord
import jakarta.persistence.EntityManager

/**
 * An entity class that soft-deletes, with the names its audit entries and the purge job need (the manifest's module and
 * entity). A module declares one as a bean, next to its entity, as it does a `RecordWithFiles`:
 * `SoftDeleteTarget(NoteRow::class.java, "notes", "Note")`. The application refuses to start when a target names an
 * entity whose manifest does not set `softDelete`, or a manifest sets it for an entity that has no target.
 */
public class SoftDeleteTarget<T : SoftDeletable>(
    public val type: Class<T>,
    public val module: String,
    public val entity: String,
)

/**
 * Restore and purge (hub `spec/soft-delete.md` sections 4 and 5), inside the caller's unit of work. Both find the row
 * through the tenant and the owner filters, so a row of another tenant, or one the caller may not see, is `404`, and so
 * is a row that is not deleted. The audit entries are written here when the audit module is installed.
 */
public class SoftDeleteOperations(
    private val em: EntityManager,
    private val audit: AuditTrail?,
) {
    /** The deleted row [id] of [type], or `404`. */
    public fun <T : SoftDeletable> findDeleted(
        type: Class<T>,
        id: Any,
    ): T {
        val row = SoftDeleteViews.including(em) { em.find(type, id) }
        if (row == null || !row.deletion.isDeleted) throw NotFoundException()
        return row
    }

    /**
     * Brings the deleted row back: the three values are cleared and the entry is `restore`. The caller gives the row its
     * new version and answers with it. The values the row had are kept, so it never clashes on a unique key.
     */
    public fun <T : SoftDeletable> restore(
        target: SoftDeleteTarget<T>,
        id: Any,
        outbox: Outbox,
    ): T {
        val row = findDeleted(target.type, id)
        row.deletion = SoftDeletion()
        (row as? VersionedRecord)?.newRecordVersion()
        // The lines of a record are shown by what its row says, so the row is written before anybody reads them.
        if (row is RecordWithLines) em.flush()
        audit?.recordChange(outbox, target.module, target.entity, AuditKind.RESTORE, id.toString())
        return row
    }

    /**
     * Removes the deleted row for good, through the ordinary delete, so the deletion handlers run (the rows of its files
     * go). The entry is `delete` with the action `purge`; earlier entries stay.
     */
    public fun <T : SoftDeletable> purge(
        target: SoftDeleteTarget<T>,
        id: Any,
        outbox: Outbox,
    ) {
        val row = findDeleted(target.type, id)
        audit?.recordChange(outbox, target.module, target.entity, AuditKind.DELETE, id.toString(), action = PURGE)
        SoftDeletePurge.purging { em.remove(row) }
    }

    public companion object {
        /** The `action` of the audit entry of a purge. */
        public const val PURGE: String = "purge"
    }
}
