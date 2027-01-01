package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.db.ImportGenerator.Companion.backtick
import com.eolentislabs.eolent.cli.db.ImportGenerator.Companion.literal

/** The search, the filters, the sorting and the paging of the list of an imported entity. */
internal class ImportListCode(
    private val entity: GenEntity,
) {
    private val name = entity.name

    /** The types of the application layer: what a list is asked for, and a page of it. */
    fun types(): String {
        val filters = entity.filters.joinToString("") { "\n    val ${backtick(it.wire)}: ${it.kotlinFilter()}? = null," }
        return """
            |/** What a list is asked for; null is no condition. [searchText] is `q`, [sortBy] `id` for the order of the table's key. */
            |data class ${name}Filter(
            |    val ids: List<UUID>? = null,$filters
            |    val searchText: String? = null,
            |    val sortBy: String = "id",
            |    val ascending: Boolean = true,
            |)
            |
            |/** Where the next page starts: after the record [id], whose value of the sorted property is [value] (empty in the order of the key). */
            |data class ${name}Position(
            |    val value: String,
            |    val id: UUID,
            |)
            |
            |/** A page of the list; [next] is null on the last. */
            |data class ${name}Page(
            |    val items: List<$name>,
            |    val next: ${name}Position?,
            |)
            |
            """.trimMargin()
    }

    /** The imports that [types] needs. */
    fun typeImports(): List<String> =
        if (entity.filters.any { it.ranged() }) listOf("com.eolentislabs.eolent.kernel.persistence.ValueFilter") else emptyList()

    fun sortable(): String = (listOf("id") + entity.sorts.map { it.wire }).joinToString { literal(it) }

    fun declaredFilters(): String {
        val declared =
            entity.filters.map { listed ->
                val type = declaredType(listed)
                val range = if (type in RANGED) ", range = true" else ""
                "ListFilter(${literal(listed.wire)}, ListFilterType.$type$range)"
            }
        return (listOf("ListFilter(\"id\", ListFilterType.UUID)") + declared).joinToString()
    }

    /** The handler's body after the request is parsed. */
    fun handler(): String {
        val arguments =
            entity.filters.joinToString("") { listed ->
                val wire = literal(listed.wire)
                val value =
                    when (listed.kotlinFilter()) {
                        "List<UUID>" -> "request.equal[$wire]?.map { it as UUID }"
                        "List<String>" -> "request.equal[$wire]?.map { it as String }"
                        else -> "request.valueFilter<${listed.property.type}>($wire)"
                    }
                "\n                ${backtick(listed.wire)} = $value,"
            }
        return """
            |        // One property at a time.
            |        if (request.sort.size > 1) throw invalid("sort")
            |        val after =
            |            request.after.takeIf { it.isNotEmpty() }?.let {
            |                if (it.size != 2) throw invalid("cursor")
            |                ${name}Position(it[0], runCatching { UUID.fromString(it[1]) }.getOrNull() ?: throw invalid("cursor"))
            |            }
            |        val filter =
            |            ${name}Filter(
            |                ids = request.equal["id"]?.map { it as UUID },$arguments
            |                searchText = request.search,
            |                sortBy = request.sort.first().property,
            |                ascending = !request.sort.first().descending,
            |            )
            |        val (page, total) = records.list(after, filter, request.limit, request.includeTotal)
            |        if (page == null) throw invalid("cursor")
            |        val next = page.next
            |        return cursors.page(page.items, request, next != null, { listOf(next!!.value, next.id.toString()) }, total)
            """.trimMargin()
    }

    private fun declaredType(listed: GenListed): String =
        when {
            listed.reference != null -> "UUID"
            listed.property.column.source.codes != null -> "TEXT"
            else -> DECLARED.getValue(listed.property.type)
        }

    private companion object {
        val DECLARED =
            mapOf(
                "Int" to "WHOLE_NUMBER",
                "Long" to "INTEGER",
                "BigDecimal" to "NUMBER",
                "Boolean" to "BOOLEAN",
                "LocalDate" to "DATE",
                "Instant" to "DATE_TIME",
                "String" to "TEXT",
                "UUID" to "UUID",
            )
        val RANGED = setOf("WHOLE_NUMBER", "INTEGER", "NUMBER", "DATE", "DATE_TIME")
    }
}

// The Kotlin type of what a filter is asked with.
internal fun GenListed.ranged(): Boolean = kotlinFilter().startsWith("ValueFilter")

internal fun GenListed.kotlinFilter(): String =
    when {
        reference != null -> "List<UUID>"
        property.column.source.codes != null || property.type == "String" -> "List<String>"
        property.type == "UUID" -> "List<UUID>"
        else -> "ValueFilter<${property.type}>"
    }
