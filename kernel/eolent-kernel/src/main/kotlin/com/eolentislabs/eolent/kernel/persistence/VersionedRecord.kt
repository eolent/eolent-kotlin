package com.eolentislabs.eolent.kernel.persistence

/**
 * A row whose version the data layer can read and move. A soft-deletable row implements it so that a delete and a restore
 * move the version, which the operations over many records need (hub `spec/many-rows.md` section 4).
 */
public interface VersionedRecord {
    /** The version the API shows of the row. */
    public val recordVersion: String

    /** Gives the row a new version. */
    public fun newRecordVersion()
}

/**
 * The deleted records of the soft-deletable entities, for the operations over many records (hub `spec/many-rows.md`): the
 * data layer implements it. A record of another tenant, or one the caller may not see, does not exist.
 */
public interface DeletedRecords {
    /** The version of the deleted record [id] of [entity], or null when there is none: it was removed for good. */
    public fun versionOf(
        module: String,
        entity: String,
        id: String,
    ): String?

    /** `404` when there is no deleted record [id], `412` when it does not have [version]. */
    public fun requireVersion(
        module: String,
        entity: String,
        id: String,
        version: String,
    )
}
