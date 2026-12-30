package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch

/** The error of a row before its detail is written, with the arguments of its message. */
internal class RowError(
    val field: String?,
    val code: ErrorCode,
    val arguments: Map<String, Any?> = emptyMap(),
)

/** What one attempt of an import found. */
internal class ImportOutcome(
    val errors: List<Pair<Int, RowError>>,
    /** Rows with no error that are not skipped. */
    val right: Int,
    val skipped: Int,
)

private class Row<T : Any>(
    val values: LinkedHashMap<String, Any?> = LinkedHashMap(),
    /** The text a reference is given by, per reference. */
    val texts: LinkedHashMap<ImportReference, String> = LinkedHashMap(),
    val errors: MutableList<RowError> = mutableListOf(),
) {
    var request: T? = null
    var skipped = false
    private var repeated = false
    val isRepeated: Boolean get() = repeated

    fun add(
        field: String?,
        code: ErrorCode,
        arguments: Map<String, Any?> = emptyMap(),
    ) {
        errors += RowError(field, code, arguments)
    }

    fun repeat(field: String) {
        if (!repeated) {
            repeated = true
            add(field, DUPLICATE)
        }
    }
}

private val DUPLICATE = ErrorCode("Eolent.Validation.Duplicate")
private val AMBIGUOUS = ErrorCode("Eolent.Validation.Ambiguous")

// A name as it is compared without case, character by character.
private fun spelledAlike(name: String): String = String(CharArray(name.length) { name[it].uppercaseChar() })

// The database compares the lower-cased name (spec/import.md section 4).
private fun normal(text: String): String = text.trim().lowercase()

/**
 * One attempt of the rows of an import inside a batch of the unit of work (hub `spec/import.md`): a batch that is
 * repeated starts with a new one. The order of the checks is the .NET implementation's.
 */
internal class ImportRun<T : Any>(
    private val action: ImportAction<T>,
    private val batch: UnitOfWorkBatch,
) {
    // The record that a row created or was skipped for, so that a later row with the same key, compared as the database
    // compares it, is seen as its repetition.
    private val records = HashMap<Any, Row<T>>()

    /** [names] has, for each row of [source], the property names as the body writes them, a repeated one included. */
    fun execute(
        source: List<Map<String, Any?>>,
        names: List<List<String>>,
    ): ImportOutcome {
        val rows = source.mapIndexed { index, row -> parse(row, names[index]) }
        action.references.filterNot { it.selfReference }.forEach { reference ->
            resolve(reference, rows.filter { reference in it.texts })
        }
        rows.filter { it.errors.isEmpty() }.forEach(::bind)
        markRepeatedKeys(rows)
        rows.filter { it.request != null }.forEach(::run)
        val clean = rows.filter { it.errors.isEmpty() }
        return ImportOutcome(
            rows.flatMapIndexed { index, row -> row.errors.map { index + 1 to it } },
            clean.count { !it.skipped },
            clean.count { it.skipped },
        )
    }

    // The properties of the row under the names of the create request; what the request does not declare is an error,
    // never ignored.
    private fun parse(
        source: Map<String, Any?>,
        names: List<String>,
    ): Row<T> {
        val row = Row<T>()
        // A property that the row holds more than once, however it is spelled, has no value to take: one error, on the
        // spelling used last.
        val repeated = names.groupBy(::spelledAlike).filterValues { it.size > 1 }
        repeated.values.forEach { row.add(it.last(), PlatformErrors.Items.INVALID) }
        for ((name, value) in source.filterKeys { spelledAlike(it) !in repeated }) {
            val reference = action.references.firstOrNull { it.textProperty.equals(name, ignoreCase = true) }
            val declared = action.properties.firstOrNull { it.equals(name, ignoreCase = true) }
            when {
                reference != null -> {
                    // A blank text names nothing, like an empty cell of a table: the same as leaving it out.
                    if (value is String && value.isNotBlank()) {
                        row.texts[reference] = value.trim()
                    } else if (value != null && value !is String) {
                        row.add(reference.textProperty, PlatformErrors.Items.INVALID)
                    }
                }

                declared == null || action.secretProperties.any { it.equals(name, ignoreCase = true) } -> {
                    row.add(name, PlatformErrors.Items.UNKNOWN_VALUE)
                }

                else -> {
                    row.values[declared] = value
                }
            }
        }
        row.texts.keys.filter { row.values[it.idProperty] != null }.forEach {
            row.add(it.textProperty, PlatformErrors.Items.INVALID)
            row.texts.remove(it)
        }
        return row
    }

    // One question to the database for all the texts given.
    private fun resolve(
        reference: ImportReference,
        rows: List<Row<T>>,
    ) {
        if (rows.isEmpty()) return
        val names = rows.map { normal(it.texts.getValue(reference)) }.distinct()
        val ask = { reference.find(names).groupBy({ normal(it.name) }, { it.id }) }
        // Self references are asked from within the item of their row.
        val found = if (reference.selfReference) ask() else batch.item(ask)
        for (row in rows) {
            val ids = found[normal(row.texts.getValue(reference))].orEmpty().distinct()
            if (ids.size == 1) {
                row.values[reference.idProperty] = ids.single().toString()
            } else {
                row.add(reference.textProperty, if (ids.isEmpty()) PlatformErrors.Items.UNKNOWN_VALUE else AMBIGUOUS)
            }
        }
    }

    private fun bind(row: Row<T>) {
        val missing =
            action.required.filter { name -> row.values[name] == null && row.texts.keys.none { it.idProperty == name } }
        if (missing.isNotEmpty()) {
            missing.forEach { row.add(it, PlatformErrors.Items.REQUIRED) }
            return
        }
        try {
            row.request = action.read(LinkedHashMap(row.values))
        } catch (invalid: ValidationException) {
            add(row, invalid)
        }
    }

    // Rows whose keys are equal as they stand are the same under any unique rule; keys that only the database takes as
    // equal are found while the rows run.
    private fun markRepeatedKeys(rows: List<Row<T>>) {
        val key = action.key ?: return
        rows
            .mapNotNull { row ->
                val value = row.request?.let(key.of) ?: return@mapNotNull null
                val parent =
                    row.texts
                        .filterKeys { it.selfReference }
                        .values
                        .map(::normal)
                Triple(value, parent, row)
            }.groupBy({ it.first to it.second }, { it.third })
            .values
            .filter { it.size > 1 }
            .forEach { same -> same.forEach { it.repeat(key.property) } }
    }

    private fun run(row: Row<T>) {
        try {
            batch.item { create(row) }
        } catch (invalid: ValidationException) {
            add(row, invalid)
        } catch (
            @Suppress("SwallowedException") violation: UniqueViolationException,
        ) {
            row.add(null, DUPLICATE)
        } catch (refused: EolentException) {
            // A refusal of the row (4xx) is its error; anything else is the request's.
            if (refused is ConcurrencyConflictException || refused.type.status !in CLIENT_ERRORS) throw refused
            row.add(null, refused.type.code, refused.arguments)
        }
    }

    private fun create(row: Row<T>) {
        for (reference in row.texts.keys.filter { it.selfReference }) {
            val before = row.errors.size
            resolve(reference, listOf(row))
            if (row.errors.size > before) return
            row.request = action.read(LinkedHashMap(row.values))
        }
        val request = checkNotNull(row.request)
        action.validate(request)
        if (row.isRepeated) return
        val key = action.key
        val existing = key?.find?.invoke(request)
        if (existing == null) {
            records[action.create(request)] = row
            return
        }
        val earlier = records[existing]
        if (earlier == null) {
            records[existing] = row
            row.skipped = true
        } else {
            earlier.repeat(key.property)
            row.repeat(key.property)
        }
    }

    // The property of the row that a JSON Pointer of the create request is about: its first segment, and the text
    // property when the row named the record by it.
    private fun add(
        row: Row<T>,
        invalid: ValidationException,
    ) {
        for (item in invalid.items) {
            val pointer = (item.location as? ProblemLocation.Pointer)?.pointer?.takeIf { it.startsWith("/") }
            val name =
                pointer
                    ?.drop(1)
                    ?.substringBefore('/')
                    ?.replace("~1", "/")
                    ?.replace("~0", "~")
            val field =
                row.texts.keys
                    .firstOrNull { it.idProperty.equals(name, ignoreCase = true) }
                    ?.textProperty ?: name
            row.add(field, item.code, item.arguments)
        }
    }

    private companion object {
        val CLIENT_ERRORS = 400..499
    }
}
