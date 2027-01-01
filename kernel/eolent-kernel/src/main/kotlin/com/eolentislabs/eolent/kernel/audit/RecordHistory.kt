package com.eolentislabs.eolent.kernel.audit

import java.time.Instant
import java.util.UUID

/** Where a page of a history ends: the time and the id of its last entry. */
public data class HistoryPosition(
    val occurredAt: Instant,
    val id: UUID,
)

/** One entry of the history of a record: where it stands and the audit entry as it was recorded. */
public data class HistoryEntry(
    val position: HistoryPosition,
    /** The audit entry, as JSON. */
    val json: String,
)

/** A page of entries, newest first, and whether older ones follow. */
public data class HistoryEntries(
    val items: List<HistoryEntry>,
    val hasMore: Boolean,
)

/**
 * The history of one record, read from the audit log (hub `spec/history.md`). The audit module offers it: an application
 * without that module has no history.
 */
public fun interface RecordHistoryReader {
    /**
     * The succeeded changes of the record [resourceId] of [resourceType] (`Sales.Order`) in [tenantId], the entries of its
     * lines included: newest first, at most [limit] of them, after [after]. It does not ask who reads: the caller has read
     * the record by the rules of its read.
     */
    public fun read(
        tenantId: UUID,
        resourceType: String,
        resourceId: String,
        limit: Int,
        after: HistoryPosition?,
    ): HistoryEntries
}

/**
 * The names of people, for a history. The identity module offers it; who may see a name is decided by the one who asks.
 */
public fun interface PersonNames {
    /** The display names of the people with these [ids] in the current tenant; one without a name to show is left out. */
    public fun names(ids: Collection<UUID>): Map<UUID, String>
}
