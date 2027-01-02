package com.eolentislabs.eolent.load

import java.math.BigDecimal
import java.time.Instant
import java.util.UUID

/** What a run did. It holds legacy identifiers, which can be personal data: it is not for a log. */
public data class LoadResult(
    /** When the snapshot of the old system was taken. */
    val readAt: Instant,
    /** Whether the user of the old database can write it; a read-only user is recommended. */
    val sourceUserCanWrite: Boolean,
    /** The counts of each entry, in the order in which they were loaded. */
    val entries: List<LoadEntryResult>,
    /** The rows that were not written. */
    val rejected: List<LoadRejection>,
    /** What the run lists of the other rows, each with its code (section 12.3), such as `not-updatable`. */
    val listed: List<LoadListed>,
    /** The records written that break a rule, have a value put in or have no owner (section 5.2). */
    val marked: List<LoadMarked>,
    /** How many values of the records this run wrote were changed by the rules of values (section 12.1). */
    val changedValues: List<LoadChangedValue>,
    /** The records deleted because their old row is gone ([LoadRequest.deleteGone]). */
    val deletedGone: Int = 0,
    /** The groups of the merge file that are not merged because some of their rows are not confirmed. */
    val unconfirmedGroups: List<LoadUnconfirmedGroup> = emptyList(),
    /** The counts of each part of `history` (section 7.2). */
    val history: List<LoadHistoryResult> = emptyList(),
    /** The counts of each part of `files` (section 11.2). */
    val files: List<LoadFileResult> = emptyList(),
)

/** What `--overwrite` and `--delete-gone` would do (hub `spec/load.md` section 9.2). */
public data class LoadConfirmation(
    /** The records that a person changed and the run would overwrite. */
    val overwritten: Int,
    /** The records that the run would delete. */
    val deleted: Int,
    /** Those of [deleted] whose old row is still there and that the entry now leaves out; the old rows of the others are gone. */
    val deletedLeftOut: Int = 0,
) {
    /** Whether the run would change none. */
    public val isEmpty: Boolean get() = overwritten == 0 && deleted == 0

    // The two ways an old record is gone, told apart where a person is asked: a change of `where` is easy to make by
    // mistake.
    internal fun cases(): String =
        if (deleted == 0) {
            ""
        } else {
            " (${deleted - deletedLeftOut} whose old row is no longer there, $deletedLeftOut whose old row is there but the " +
                "entry leaves it out)"
        }
}

/** A record written with a mark. */
public data class LoadMarked(
    val entity: String,
    val legacyId: String,
    val id: UUID,
    /** The field, or empty when the mark is of the record. */
    val field: String,
    val code: String,
) {
    /** Without the legacy identifier, which can be personal data. */
    override fun toString(): String = "$entity $id $field $code"
}

/** Values of one field that a rule changed: trimmed, blank or rounded. */
public data class LoadChangedValue(
    val entity: String,
    val field: String,
    val rule: String,
    val count: Int,
    /** For `rounded`: what was added to the values in all. */
    val difference: BigDecimal,
)

/** The counts of one entry. [read] is the sum of the counts before [goneAbsent]. */
public class LoadEntryResult internal constructor(
    /** The entity, `Module.Entity`. */
    public val entity: String,
    /** The name of the entry in legacy identifiers. */
    public val table: String,
) {
    /** The rows read. */
    public var read: Int = 0
        internal set

    /** The records written. */
    public var created: Int = 0
        internal set

    /** The rows that an earlier run loaded and that have not changed. */
    public var unchanged: Int = 0
        internal set

    /** The rows whose record a second run brought up to date. */
    public var updated: Int = 0
        internal set

    /** The rows whose record is kept as it is. */
    public var kept: Int = 0
        internal set

    /** The rows whose record was deleted or purged in the application; it stays so. */
    public var deleted: Int = 0
        internal set

    /** The rows whose record was erased; they are never loaded again. */
    public var erased: Int = 0
        internal set

    /** The rows merged into the record of another row. */
    public var merged: Int = 0
        internal set

    /** The rows that were not written. */
    public var rejected: Int = 0
        internal set

    /** The rows that the conditions of the entry leave out. */
    public var leftOut: Int = 0
        internal set

    /** The records still here whose old row is no longer there, deleted by this run or kept. */
    public var goneAbsent: Int = 0
        internal set

    /** The records still here whose old row is there and that the entry leaves out, deleted by this run or kept. */
    public var goneLeftOut: Int = 0
        internal set
}

/** The counts of the old changes of one part of `history`. [read] is the sum of the others. */
public class LoadHistoryResult internal constructor(
    /** The entity, `Module.Entity`. */
    public val entity: String,
    /** The table of the changes. */
    public val from: String,
) {
    /** The rows read. */
    public var read: Int = 0
        internal set

    /** The audit entries published. */
    public var written: Int = 0
        internal set

    /** The changes that an earlier run carried. */
    public var unchanged: Int = 0
        internal set

    /** The changes of a row that has no record here. */
    public var notLoaded: Int = 0
        internal set

    /** The changes of a record that was deleted or purged in the application. */
    public var deleted: Int = 0
        internal set

    /** The changes of an erased record; they are never carried. */
    public var erased: Int = 0
        internal set

    /** The changes older than the retention period. */
    public var expired: Int = 0
        internal set

    /** The changes that could not be read. */
    public var rejected: Int = 0
        internal set
}

/** The counts of one part of `files`. [read] is the sum of the others. */
public class LoadFileResult internal constructor(
    /** The entity, `Module.Entity`. */
    public val entity: String,
    /** The table of the files. */
    public val from: String,
) {
    /** The rows read. */
    public var read: Int = 0
        internal set

    /** The files added. */
    public var added: Int = 0
        internal set

    /** The files that an earlier run added, whether or not a person has removed them since. */
    public var unchanged: Int = 0
        internal set

    /** The rows with no path. */
    public var noFile: Int = 0
        internal set

    /** The rows of a record that is not here. */
    public var notLoaded: Int = 0
        internal set

    /** The rows of a record that was deleted or purged in the application. */
    public var deleted: Int = 0
        internal set

    /** The rows of an erased record; their files are never added. */
    public var erased: Int = 0
        internal set

    /** The files that are not in the folder. */
    public var missing: Int = 0
        internal set

    /** The files that the folder or the rules of the files module refuse. */
    public var refused: Int = 0
        internal set

    /** The rows that could not be read. */
    public var rejected: Int = 0
        internal set
}

/** One row that was not written. */
public data class LoadRejection(
    val entity: String,
    /** The old row; null when it has no usable key. */
    val legacyId: String?,
    /** The field, when the reason is of one. */
    val field: String?,
    /** The reason, as a create would report it. */
    val code: String,
) {
    /** Without the legacy identifier, which can be personal data. */
    override fun toString(): String = "$entity ${field.orEmpty()} $code"
}

/** An old row the run lists. */
public data class LoadListed(
    val entity: String,
    val legacyId: String,
    /** Why it is listed. */
    val code: String,
    /** For `kept`: the old row changed too. */
    val conflict: Boolean = false,
) {
    /** Without the legacy identifier, which can be personal data. */
    override fun toString(): String = "$entity $code"
}
