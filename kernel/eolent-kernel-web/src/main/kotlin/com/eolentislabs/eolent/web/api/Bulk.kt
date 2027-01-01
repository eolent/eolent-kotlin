package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.fasterxml.jackson.annotation.JsonInclude

/** The type of a property of `set` of `change-many`: that of its JSON value. A date, an id or a code is a string. */
public enum class BulkType {
    STRING,
    INTEGER,
    NUMBER,
    BOOLEAN,
}

/** A property of the update request that `set` may carry. Unique keys, secrets and lines are not listed. */
@Target()
@Retention(AnnotationRetention.RUNTIME)
public annotation class BulkProperty(
    val name: String,
    val type: BulkType = BulkType.STRING,
)

/**
 * Marks the handler of an operation over many records (hub `spec/many-rows.md`), which takes the request itself: the body
 * is described and checked from it. [set] lists what `set` may carry, for `change-many` only.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
public annotation class EolentBulk(
    val set: Array<BulkProperty> = [],
)

/** A record of a request or an answer: in an answer, the version it has now; none for a record removed for good. */
public data class BulkItem(
    val id: String,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val version: String?,
) {
    /** `412` when [current] is not the version the person saw. The record's rules are then not applied. */
    public fun requireVersion(current: String) {
        if (version != current) throw PlatformException(PlatformErrors.PRECONDITION_FAILED)
    }
}

/** What is wrong with one record. */
public data class BulkRowError(
    /** The position in `items`, from 1. */
    val row: Int,
    val id: String,
    /** The code that the operation for one record would report. */
    val code: String,
    /** The property of `set`; absent when the error is of the record as a whole. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val field: String? = null,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val detail: String? = null,
)

/** The answer of many records: every record done, or none and every wrong one. */
public data class BulkResponse(
    /** The records done: all, or 0 when [errors] is not empty. */
    val changed: Int,
    /** The records in the order of the request; empty when there are errors. */
    val items: List<BulkItem>,
    val errors: List<BulkRowError>,
    @get:JsonInclude(JsonInclude.Include.NON_NULL) val errorsTruncated: Boolean? = null,
)
