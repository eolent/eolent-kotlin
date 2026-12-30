package com.eolentislabs.eolent.kernel.persistence

/**
 * A unique index or constraint refused a save: another request saved the same value first. It is a typed error, so the
 * application answers with the message of its own check (a `409` or a validation item), not with a database error.
 */
public class UniqueViolationException(
    /** The name of the index or constraint as it was created, without a table prefix; null when the database did not say. */
    public val constraintName: String?,
    cause: Throwable? = null,
    /** The table of the rule; null when the database did not say. */
    public val tableName: String? = null,
) : RuntimeException("A unique index rejected the save" + (constraintName?.let { " ($it)." } ?: "."), cause)
