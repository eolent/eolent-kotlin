package com.eolentislabs.eolent.load

import org.hibernate.metamodel.mapping.SelectableMapping
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.Connection
import java.sql.ResultSet

/** A unique index of the table of an entity, as the properties of its columns. */
internal class UniqueIndex(
    val properties: List<String>,
    /** Whether it holds only for the records that are not deleted. */
    val deletedLeftOut: Boolean,
)

/** The unique indexes of a table, and how the database compares the texts of its columns. */
internal class TableUniques(
    val indexes: List<UniqueIndex>,
    /** The properties whose columns are compared without case, and without accents. */
    val ignoreCase: Set<String>,
    val ignoreAccents: Set<String>,
)

/**
 * The unique indexes that the database has on the table of an entity. One with a column of no property, or with a
 * condition that is not "is not null" or "not deleted", is not read.
 */
internal object LoadIndexes {
    private const val COLUMN = """("[^"]+"|`[^`]+`|\w+)"""
    private const val DELETED = """("is_?deleted"|`is_?deleted`|is_?deleted)"""
    private val NOT_NULL = Regex("""^\s*$COLUMN\s+IS\s+NOT\s+NULL\s*$""", RegexOption.IGNORE_CASE)
    private val NOT_DELETED = Regex("""^\s*(NOT\s+$DELETED|$DELETED\s*(=|\bIS\b)\s*(FALSE|0))\s*$""", RegexOption.IGNORE_CASE)
    private val AND = Regex("""\bAND\b""", RegexOption.IGNORE_CASE)

    fun read(
        persister: AbstractEntityPersister,
        connection: Connection,
    ): TableUniques {
        val properties = properties(persister)
        val table = plain(persister.tableName.substringAfterLast('.'))
        val mysql = connection.metaData.databaseProductName.startsWith("MySQL", ignoreCase = true)
        val collations = if (mysql) collations(connection, table) else emptyMap()
        val schema = if (mysql) null else connection.schema
        val indexes =
            connection.metaData.getIndexInfo(connection.catalog, schema, table, true, false).use(::columns)

        fun comparing(how: String): Set<String> =
            collations
                .filterValues { how in it }
                .keys
                .mapNotNull(properties::get)
                .toSet()
        return TableUniques(
            indexes.mapNotNull { (columns, deletedLeftOut) ->
                val named = columns.mapNotNull(properties::get)
                val whole = named.size == columns.size && persister.identifierPropertyName !in named
                UniqueIndex(named, deletedLeftOut).takeIf { whole }
            },
            comparing("_ci"),
            comparing("_ai_ci"),
        )
    }

    /**
     * Whether the condition of an index leaves deleted records out; null when a part of it is not understood, so the
     * index is not read.
     */
    fun deletedLeftOut(condition: String): Boolean? {
        if (condition.isBlank()) return false
        var leftOut = false
        for (term in condition.replace('(', ' ').replace(')', ' ').split(AND)) {
            when {
                NOT_DELETED.matches(term) -> leftOut = true
                !NOT_NULL.matches(term) -> return null
            }
        }
        return leftOut
    }

    // The property of each column that has one of its own.
    private fun properties(persister: AbstractEntityPersister): Map<String, String> =
        buildMap {
            persister.attributeMappings.forEach { attribute ->
                (attribute as? SelectableMapping)?.let { put(plain(it.selectionExpression), attribute.attributeName) }
            }
            (persister.identifierMapping as? SelectableMapping)?.let {
                put(plain(it.selectionExpression), persister.identifierPropertyName)
            }
        }

    // The columns of each index whose condition is understood, and whether it leaves deleted records out.
    private fun columns(found: ResultSet): List<Pair<List<String>, Boolean>> {
        val indexes = LinkedHashMap<String, MutableList<String>>()
        val conditions = HashMap<String, Boolean?>()
        while (found.next()) {
            val name = found.getString("INDEX_NAME") ?: continue
            // A part that is an expression has no column on MySQL: the index says nothing of a property then.
            indexes.getOrPut(name) { mutableListOf() } += plain(found.getString("COLUMN_NAME") ?: "")
            conditions[name] = deletedLeftOut(found.getString("FILTER_CONDITION").orEmpty())
        }
        return indexes.mapNotNull { (name, columns) -> conditions[name]?.let { columns to it } }
    }

    private fun plain(name: String): String = name.trim('"', '`').lowercase()

    private fun collations(
        connection: Connection,
        table: String,
    ): Map<String, String> =
        connection
            .prepareStatement(
                "select column_name, collation_name from information_schema.columns " +
                    "where table_schema = database() and table_name = ? and collation_name is not null",
            ).use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { found ->
                    buildMap { while (found.next()) put(plain(found.getString(1)), found.getString(2)) }
                }
            }
}
