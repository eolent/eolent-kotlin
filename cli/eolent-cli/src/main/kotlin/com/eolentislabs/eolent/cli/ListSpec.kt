package com.eolentislabs.eolent.cli

import java.security.MessageDigest

/**
 * What the list of an entity filters and sorts by, and the parts of its code that depend on it. A list sorts by
 * `createdAt` (newest first), by the field that names a row when every row has one, by the order of a lookup and by the
 * fields asked for with `sortable` (one that may be empty has its empty values last). It filters by `id`, by each
 * reference and owner, by the fields of fixed values and by the fields asked for with `filterable`. A sort has an index
 * (tenant, field, id), so a page is read from it; a filter has one only for a reference and for a field asked for: a
 * field of few values gains little, and every index costs each write. A sort by a field that may be empty puts the empty
 * values last (`nulls last`, which MySQL has emulated), so its index does not give that order, except ascending on
 * PostgreSQL: the database then sorts the rows of the tenant for a page.
 */
internal class ListSpec(
    private val fields: List<EntityField>,
    private val name: RowName,
    key: EntityKey?,
    private val lookup: Boolean,
) {
    private val display: EntityField? = name.column

    /** The fields the list sorts by besides `createdAt`. */
    val sorts: List<EntityField> =
        fields.filter {
            it.sortable || (FieldQueries.canSort(it) && (it == display || (lookup && it.name == "sortOrder")))
        }

    // The sorts that some records have no value of: those come last, and a position says whether it has one.
    private val optionalSorts: List<EntityField> = sorts.filter { !it.required }

    // The filters besides the id, the references and the owner: those are written with the references.
    private val values: List<EntityField> = fields.filter { it.reference == null && !it.owner && (it.values.isNotEmpty() || it.filterable) }

    // A unique index of the key alone, or of a number (unique in its tenant), serves it already.
    private val unique: Set<EntityField> = setOfNotNull(key?.takeIf { it.within == null }?.field) + fields.filter { it.numbered }

    // The column that names a row keeps an index for the search and the pickers, also when it cannot be sorted by; a
    // longer one than an index entry takes is left without.
    private val displayIndex: List<String>? =
        name.text?.takeIf { it.length <= DISPLAY_INDEX_MAX && it !in unique }?.let {
            if (it in sorts) listOf(it.column, "id") else listOf(it.column)
        }

    private fun indexes(table: String): List<Pair<String, String>> {
        val columns = mutableListOf<List<String>>()
        displayIndex?.let { columns += it }
        sorts.filter { it != name.text && it !in unique }.forEach { columns += listOf(it.column, "id") }
        // A reference is filtered by; a filter asked for is too, unless the index of its sort serves it.
        fields
            .filter { !it.owner && (it.reference != null || (it.filterable && it !in sorts)) && it !in unique }
            .forEach { if (it != name.text) columns += listOf(it.column) }
        return columns.map { indexName(table, it.first()) to (listOf("tenant_id") + it).joinToString() }
    }

    fun flags(): Set<String> =
        setOfNotNull(
            "Sorts".takeIf { sorts.isNotEmpty() },
            "OptionalSorts".takeIf { optionalSorts.isNotEmpty() },
            "ValueFilters".takeIf { values.isNotEmpty() },
            "FilterDecimal".takeIf { values.any { it.type == FieldType.DECIMAL } },
            "FilterDate".takeIf { values.any { it.type == FieldType.DATE } },
        )

    fun values(table: String): Map<String, String> =
        mapOf(
            "SortableList" to (listOf("createdAt") + sorts.map { it.name }).joinToString { "\"$it\"" },
            "SortWords" to (sorts.map { it.name } + "createdAt").let { names -> names.joinToString { "`$it`" } },
            "SortKeyCases" to sorts.joinToString("\n") { "            \"${it.name}\" -> ${keyOf(it)}" },
            "EmptyLast" to if (optionalSorts.isEmpty()) "" else "\${emptyLast(it.property)}",
            "Keyset" to keyset(),
            "OptionalSortList" to optionalSorts.joinToString { "\"${it.name}\"" },
            "KeyCases" to sorts.joinToString("\n") { "            \"${it.name}\" -> ${parsed(it)}" },
            "ValueFilters" to values.joinToString("") { ", ${annotation(it)}" },
            "ValueFilterArguments" to
                values.joinToString("\n") { "                ${it.name}Filter = request.valueFilter(\"${it.name}\")," },
            "QueryValueFilters" to
                values.joinToString("\n") { "    val ${it.name}Filter: ValueFilter<${it.type.kotlin}>? = null," },
            "ValueConditions" to
                values.joinToString("\n") {
                    "        query.${it.name}Filter?.let { filterBy(\"${it.name}\", it, conditions, parameters) }"
                },
            "PostgresIndexes" to
                indexes(table).joinToString("") { (index, columns) -> "create index $index on $table ($columns);\n" },
            "MysqlIndexes" to indexes(table).joinToString("") { (index, columns) -> ",\n    index $index ($columns)" },
        )

    // The condition that starts a page after a position: its value of the sort, then the id.
    private fun keyset(): String {
        val same = "r.\$property \$compared :p_key or (r.\$property = :p_key and r.id \$compared :p_id)"
        val parsed = { text: String ->
            if (sorts.isEmpty()) "Instant.parse($text)" else "keyValue(property, $text)"
        }
        if (optionalSorts.isEmpty()) {
            return "            conditions += \"($same)\"\n" +
                "            parameters[\"p_key\"] = ${parsed("after.key")}"
        }
        return """
            |            // A row without a value comes after every row with one, in both directions; its position is empty.
            |            val optional = property in EMPTY_LAST
            |            if (optional && after.key.isEmpty()) {
            |                conditions += "(r.${'$'}property is null and r.id ${'$'}compared :p_id)"
            |            } else {
            |                val empty = if (optional) " or r.${'$'}property is null" else ""
            |                conditions += "($same${'$'}empty)"
            |                parameters["p_key"] = ${parsed("if (optional) after.key.removePrefix(\"=\") else after.key")}
            |            }
            """.trimMargin()
    }

    // Of a field that may be empty, no value is written as nothing and a value starts with `=`: an empty text is a value.
    private fun keyOf(field: EntityField): String =
        when {
            !field.required -> "e.${field.name}?.let { value -> \"=\$value\" }.orEmpty()"
            field.type == FieldType.STRING -> "e.${field.name}"
            else -> "e.${field.name}.toString()"
        }

    private fun parsed(field: EntityField): String =
        when (field.type) {
            FieldType.STRING -> "text"
            FieldType.INT -> "text.toInt()"
            FieldType.LONG -> "text.toLong()"
            FieldType.DECIMAL -> "BigDecimal(text)"
            FieldType.DATE -> "LocalDate.parse(text)"
            FieldType.DATETIME -> "Instant.parse(text)"
            FieldType.BOOL, FieldType.GUID, FieldType.SECRET, FieldType.JSON -> error("${field.name} cannot be sorted by")
        }

    private fun annotation(field: EntityField): String {
        val (type, range) =
            when (field.type) {
                FieldType.STRING -> "TEXT" to false
                FieldType.INT -> "WHOLE_NUMBER" to true
                FieldType.LONG -> "INTEGER" to true
                FieldType.DECIMAL -> "NUMBER" to true
                FieldType.BOOL -> "BOOLEAN" to false
                FieldType.DATE -> "DATE" to true
                FieldType.DATETIME -> "DATE_TIME" to true
                FieldType.GUID -> "UUID" to false
                FieldType.SECRET, FieldType.JSON -> error("${field.name} cannot be filtered by")
            }
        return "ListFilter(\"${field.name}\", ListFilterType.$type" + (if (range) ", range = true)" else ")")
    }

    // PostgreSQL cuts a longer name short and MySQL refuses it: a cut name ends with a digest, so that two stay apart.
    private fun indexName(
        table: String,
        column: String,
    ): String {
        val full = "ix_${table}_$column"
        if (full.length <= NAME_MAX) return full
        val digest = MessageDigest.getInstance("SHA-256").digest(full.toByteArray())
        val tail = digest.take(DIGEST_BYTES).joinToString("") { "%02x".format(it) }
        return full.take(NAME_MAX - tail.length - 1) + "_" + tail
    }

    private companion object {
        const val NAME_MAX = 63
        const val DIGEST_BYTES = 4
    }
}
