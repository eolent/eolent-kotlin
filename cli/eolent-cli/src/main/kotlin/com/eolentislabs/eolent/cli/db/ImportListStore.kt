package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.db.ImportGenerator.Companion.backtick
import com.eolentislabs.eolent.cli.db.ImportGenerator.Companion.literal

/** The part of the list of an imported entity that its store has: the conditions, the order and the page. */
internal class ImportListStore(
    private val entity: GenEntity,
) {
    private val name = entity.name

    // The sorts that some records have no value of: an empty column, or a part that may be missing.
    private val optionalSorts: List<GenListed> = entity.sorts.filter { mayBeEmpty(it.property) }

    private fun mayBeEmpty(property: GenProperty): Boolean = property.nullable || property.part.optional

    /** The conditions of the filters besides the identifiers and the search. */
    fun conditions(): String = entity.filters.joinToString("", transform = ::condition)

    /** The list of the store; [items] are the names of the selected items of the query. */
    fun list(items: List<String>): String {
        val sorted = entity.sorts.isNotEmpty()
        val ordering =
            if (sorted) {
                sortedOrder()
            } else {
                "        val order: String\n" +
                    keyOrder().lines().joinToString("\n") { it.removePrefix("    ") }
            }
        val position = if (sorted) sortedPosition(items) else keyPosition()
        return """
            |    override fun list(
            |        after: ${name}Position?,
            |        filter: ${name}Filter,
            |        limit: Int,
            |    ): ${name}Page? {
            |        val (conditions, parameters) = conditions(filter)
            |        val beyond = if (filter.ascending) ">" else "<"
            |        val direction = if (filter.ascending) "asc" else "desc"
            |$ordering
            |        val found = rows(conditions, parameters, limit + 1, order)
            |        val next = if (found.size > limit) position(found[limit - 1], filter.sortBy) else null
            |        return ${name}Page(show(found.take(limit)), next)
            |    }
            |$position
            """.trimMargin()
    }

    // The page in the order of the table's key, which the cursor never holds.
    private fun keyOrder(): String {
        val key = entity.root.keyType
        return """
            |            if (after != null) {
            |                // The cursor holds the identifier; the key it stands for is looked up here and never leaves the server.
            |                val start =
            |                    em
            |                        .createQuery("select r.key from ${entity.root.rowClass} r where r.${entity.root.identifierMember} = :id", $key::class.javaObjectType)
            |                        .setParameter("id", after.id)
            |                        .resultList
            |                        .singleOrNull() ?: return null
            |                conditions += "r.key ${'$'}beyond :after"
            |                parameters["after"] = start
            |            }
            |            order = "r.key ${'$'}direction"
            """.trimMargin()
    }

    private fun sortedOrder(): String {
        val byKey = keyOrder()
        val columns = entity.sorts.joinToString("\n") { "                ${literal(it.wire)} -> ${literal(column(it.property))}" }
        val parsed =
            entity.sorts.joinToString("\n") { "                        ${literal(it.wire)} -> ${parsed(it.property)}" }
        if (optionalSorts.isNotEmpty()) return optionalOrder(byKey, columns, parsed)
        return """
                |        val order: String
                |        if (filter.sortBy == "id") {
                |$byKey
                |        } else {
                |            val column =
                |                when (filter.sortBy) {
                |$columns
                |                    else -> return null
                |                }
                |            if (after != null) {
                |                val value: Any =
                |                    runCatching {
                |                        when (filter.sortBy) {
                |$parsed
                |                            else -> null
                |                        }
                |                    }.getOrNull() ?: return null
                |                conditions += "(${'$'}column ${'$'}beyond :value or (${'$'}column = :value and r.${entity.root.identifierMember} ${'$'}beyond :afterId))"
                |                parameters["value"] = value
                |                parameters["afterId"] = after.id
                |            }
                |            order = "${'$'}column ${'$'}direction, r.${entity.root.identifierMember} ${'$'}direction"
                |        }
            """.trimMargin()
    }

    // The same, where some records have no value of a sort: they come last in both directions, wherever the database
    // itself puts them, and an empty value in the position says that the last record had none.
    private fun optionalOrder(
        byKey: String,
        columns: String,
        parsed: String,
    ): String {
        val names = optionalSorts.joinToString { literal(it.wire) }
        val id = "r.${entity.root.identifierMember}"
        return """
                |        val order: String
                |        if (filter.sortBy == "id") {
                |$byKey
                |        } else {
                |            val column =
                |                when (filter.sortBy) {
                |$columns
                |                    else -> return null
                |                }
                |            val optional = filter.sortBy in setOf($names)
                |            if (after != null) {
                |                parameters["afterId"] = after.id
                |                if (optional && after.value.isEmpty()) {
                |                    conditions += "(${'$'}column is null and $id ${'$'}beyond :afterId)"
                |                } else {
                |                    val text = if (optional) after.value.removePrefix("=") else after.value
                |                    val value: Any =
                |                        runCatching {
                |                            when (filter.sortBy) {
                |${parsed.replace("after.value", "text").prependIndent("    ")}
                |                                else -> null
                |                            }
                |                        }.getOrNull() ?: return null
                |                    val empty = if (optional) " or ${'$'}column is null" else ""
                |                    conditions += "(${'$'}column ${'$'}beyond :value or (${'$'}column = :value and $id ${'$'}beyond :afterId)${'$'}empty)"
                |                    parameters["value"] = value
                |                }
                |            }
                |            val last = if (optional) " nulls last" else ""
                |            order = "${'$'}column ${'$'}direction${'$'}last, $id ${'$'}direction"
                |        }
            """.trimMargin()
    }

    // The record the next page starts after, as the row holds its values.
    private fun sortedPosition(items: List<String>): String {
        val values =
            entity.sorts.joinToString("\n") {
                val row = "(row[${items.indexOf(it.property.part.alias)}] as ${it.property.part.table.rowClass})"
                if (mayBeEmpty(it.property)) {
                    val part = if (it.property.part.optional) "${row.dropLast(1)}?)?" else row
                    return@joinToString "                ${literal(it.wire)} -> " +
                        "$part.${backtick(it.property.column.member)}?.let { value -> \"=\$value\" }.orEmpty()"
                }
                val absent = if (it.property.column.optionalInRow) "!!" else ""
                val text = if (it.property.column.type == "String") "" else ".toString()"
                "                ${literal(it.wire)} -> $row.${backtick(it.property.column.member)}$absent$text"
            }
        return """
                |
                |    // The record the next page starts after, as the row holds its values.
                |    private fun position(
                |        row: Array<Any?>,
                |        sortBy: String,
                |    ): ${name}Position =
                |        ${name}Position(
                |            when (sortBy) {
                |$values
                |                else -> ""
                |            },
                |            checkNotNull((row[0] as ${entity.root.rowClass}).${entity.root.identifierMember}),
                |        )
            """.trimMargin()
    }

    private fun keyPosition(): String =
        """
                |
                |    private fun position(
                |        row: Array<Any?>,
                |        sortBy: String,
                |    ): ${name}Position = ${name}Position("", checkNotNull((row[0] as ${entity.root.rowClass}).${entity.root.identifierMember}))
        """.trimMargin()

    /** The bounds of a filter, for the store that has one. */
    fun helpers(): String =
        if (entity.filters.none { it.ranged() }) {
            ""
        } else {
            """
            |
            |    // The values and bounds of a filter as conditions on [column]; [convert] makes what the row holds.
            |    private fun <T : Any> bounded(
            |        column: String,
            |        name: String,
            |        filter: ValueFilter<T>,
            |        conditions: MutableList<String>,
            |        parameters: MutableMap<String, Any>,
            |        convert: (T) -> Any = { it },
            |    ) {
            |        if (filter.anyOf.isNotEmpty()) {
            |            conditions += "${'$'}column in :${'$'}name"
            |            parameters[name] = filter.anyOf.map(convert)
            |        }
            |        listOf("Gte" to ">=", "Gt" to ">", "Lte" to "<=", "Lt" to "<")
            |            .zip(listOf(filter.gte, filter.gt, filter.lte, filter.lt))
            |            .forEach { (bound, value) ->
            |                if (value == null) return@forEach
            |                conditions += "${'$'}column ${'$'}{bound.second} :${'$'}name${'$'}{bound.first}"
            |                parameters[name + bound.first] = convert(value)
            |            }
            |    }
            |
            """.trimMargin()
        }

    private fun column(property: GenProperty): String = property.part.alias + "." + property.column.member

    // The value of the cursor as the row's property has it.
    private fun parsed(property: GenProperty): String =
        when (property.column.type) {
            "String" -> "after.value"
            "Int" -> "after.value.toInt()"
            "Long" -> "after.value.toLong()"
            "BigDecimal" -> "BigDecimal(after.value)"
            else -> "${property.column.type}.parse(after.value)"
        }

    private fun condition(listed: GenListed): String {
        val wire = backtick(listed.wire)
        val property = listed.property
        val column = column(property)
        val asked = "${listed.wire}Asked"
        val parameter = "filter_${listed.wire}"

        fun block(body: String) = "|        filter.$wire?.let { $asked ->\n$body|        }\n"

        // An empty list of keys matches no record.
        fun keys(found: String) =
            """
            ||            val keys = $found
            ||            if (keys.isEmpty()) {
            ||                conditions += "1 = 0"
            ||            } else {
            ||                conditions += "$column in :$parameter"
            ||                parameters["$parameter"] = keys
            ||            }
            """.trimMargin() + "\n"
        val reference = listed.reference
        val codes = property.column.source.codes
        val text =
            when {
                reference?.target != null -> {
                    block(
                        "|            conditions += \"$column in (select t.key from ${reference.target.rowClass} t where " +
                            "t.${reference.target.identifierMember} in :$parameter)\"\n" +
                            "|            parameters[\"$parameter\"] = $asked\n",
                    )
                }

                reference != null -> {
                    val lookup = reference.module!!.replaceFirstChar { it.lowercase() } + reference.entity
                    val narrow = if (property.column.type == "Int") ".map { it.toInt() }" else ""
                    block(keys("$lookup.keysOfIds($asked).values$narrow.toList()"))
                }

                codes != null -> {
                    val named = codes.filter { it.name != null }
                    val stored =
                        if (named.isEmpty()) {
                            "it"
                        } else {
                            "when (it) { ${named.joinToString("") { "${literal(it.name!!)} -> ${literal(it.value)}; " }}else -> it }"
                        }
                    val convert =
                        when (property.column.type) {
                            "Int" -> "$asked.mapNotNull { ($stored).toIntOrNull() }"
                            "Long" -> "$asked.mapNotNull { ($stored).toLongOrNull() }"
                            else -> "$asked.map { $stored }"
                        }
                    "|        // A code is asked for by its name; a stored code without a name is asked for as stored.\n" +
                        block(keys(convert))
                }

                listed.ranged() -> {
                    // The database keeps such a time without a zone: the bounds are asked for as instants.
                    val convert = if (property.column.type == "LocalDateTime") " { time.local(it) }" else ""
                    "|        filter.$wire?.let { bounded(\"$column\", \"$parameter\", it, conditions, parameters)$convert }\n"
                }

                else -> {
                    block(keys(asked))
                }
            }
        return text.trimMargin() + "\n"
    }
}
