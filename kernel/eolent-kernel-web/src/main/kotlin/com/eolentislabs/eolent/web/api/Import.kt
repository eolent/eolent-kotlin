package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.DepartmentNames
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.web.openapi.ApiNotNull
import com.fasterxml.jackson.annotation.JsonInclude

/**
 * The import of one entity (hub `spec/import.md`): what a module supplies so that the kernel can check or create many
 * records from rows. A module makes it a bean, which is checked against its manifest at startup, and answers
 * `POST {collectionPath}/actions/import` with [ImportEndpoints.run] from a handler marked
 * `@EolentOperation("{operationPrefix}Import", idempotent = true, alsoRequires = [createPermission], dryRunUnkeyed = true)`.
 *
 * [T] is the create request as [read] gives it. Every function runs inside the batch of the import, in a transaction of
 * the current tenant; a unit of work they open is a part of it, and nothing they do is kept unless the whole import is.
 */
public class ImportAction<T : Any>(
    /** The manifest name of the module. */
    public val module: String,
    /** The name of the entity in the manifest, which declares `import`. */
    public val entity: String,
    public val collectionPath: String,
    /** The `operationId` without its verb: `contractsContracts`. */
    public val operationPrefix: String,
    public val importPermission: String,
    public val createPermission: String,
    /** The properties of the create request. Any other property of a row is an error of the row. */
    public val properties: Set<String>,
    /** The row as the create request; throws a validation problem for a value of the wrong type. */
    public val read: (Map<String, Any?>) -> T,
    /** The validation of the create request; it runs for a row that is then skipped too. */
    public val validate: (T) -> Unit,
    /** The ordinary create use case, with its own unit of work; answers the id of the new record. */
    public val create: (T) -> Any,
    /** The properties a row must have; a missing one is `Eolent.Validation.Required`. */
    public val required: Set<String> = emptySet(),
    /** The unique key, or null for an entity that skips nothing. */
    public val key: ImportKey<T>? = null,
    public val references: List<ImportReference> = emptyList(),
    /** The properties that hold a secret of the record: a row must not have them. */
    public val secretProperties: Set<String> = emptySet(),
)

/** The unique key of an imported entity. */
public class ImportKey<T : Any>(
    /** The property an error about the key names. */
    public val property: String,
    /** The key of a row, or null when it has none; a key within a parent is a pair of both. */
    public val of: (T) -> Any?,
    /** The id of the record the caller can see that has the row's key, or null. It compares as the unique index does. */
    public val find: (T) -> Any?,
)

/** A property that links a record and can be given as the text that names it: `partnerId`, or `partner`. */
public class ImportReference(
    public val idProperty: String,
    /**
     * The visible records whose name is one of these, which come trimmed and in lower case; the comparison disregards case
     * and surrounding spaces.
     */
    public val find: (List<String>) -> List<ImportMatch>,
    /** The link is to the imported entity itself, so a row may name the record of an earlier row. */
    public val selfReference: Boolean = false,
) {
    public val textProperty: String = idProperty.removeSuffix("Id")

    init {
        require(textProperty != idProperty && textProperty.isNotEmpty()) { "A reference property ends in Id: $idProperty" }
    }
}

/** References that every module names the same way. */
public object ImportReferences {
    /**
     * `departmentId` of a record owned by a department, which a row may give as `department`, the name: among the
     * departments the caller may name, as for a create (the caller's own, or all with [writeAll], the entity's
     * permission). Any other name is `Eolent.Validation.UnknownValue`, and so is every name with [DepartmentNames.NONE].
     */
    public fun department(
        writeAll: String,
        departments: DepartmentNames,
    ): ImportReference =
        ImportReference(
            "departmentId",
            find = { names ->
                val scope = RecordScopes.current
                if (scope == null) {
                    emptyList()
                } else {
                    departments
                        .findActive(names, scope.departmentIds.takeUnless { scope.holds(writeAll) })
                        .map { ImportMatch(it.name, it.id) }
                }
            },
        )
}

public data class ImportMatch(
    val name: String,
    val id: Any,
)

/** The body of an import. */
public data class ImportRequest(
    val dryRun: Boolean,
    val rows: List<Map<String, Any?>>,
)

/** What is wrong in one row, counted from 1. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class ImportRowError(
    val row: Int,
    val field: String?,
    val code: String,
    val detail: String? = null,
)

/** The answer to an import: [wouldCreate] for a check, [created] for a create. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public data class ImportResponse(
    val dryRun: Boolean,
    val wouldCreate: Int?,
    val created: Int?,
    val skipped: Int,
    val errors: List<ImportRowError>,
    /** Present, and true, only when [errors] was capped. */
    @ApiNotNull
    val errorsTruncated: Boolean?,
)
