package com.eolentislabs.eolent.load

import org.hibernate.metamodel.mapping.SelectableMapping
import org.hibernate.persister.entity.AbstractEntityPersister
import java.sql.Connection
import java.sql.ResultSet

/** A unique index of the table of an entity, as the properties of its columns. */
internal class UniqueIndex(
    val properties: List<String>,
    /** Whether the database compares its texts without case, and without accents. */
    val ignoreCase: Boolean,
    val ignoreAccents: Boolean,
)

/**
 * The unique indexes that the database has on the table of an entity. One with a column of no property, or with a
 * condition that is not "is not null" or about deleted rows, is not read.
 */
internal object LoadIndexes {
    fun read(
        persister: AbstractEntityPersister,
        connection: Connection,
    ): List<UniqueIndex> {
        val properties = properties(persister)
        val table = plain(persister.tableName.substringAfterLast('.'))
        val mysql = connection.metaData.databaseProductName.startsWith("MySQL", ignoreCase = true)
        val collations = if (mysql) collations(connection, table) else emptyMap()
        val schema = if (mysql) null else connection.schema
        val indexes =
            connection.metaData.getIndexInfo(connection.catalog, schema, table, true, false).use(::columns)
        return indexes.mapNotNull { columns ->
            val named = columns.mapNotNull(properties::get)
            val whole = named.size == columns.size && persister.identifierPropertyName !in named
            val texts = columns.mapNotNull(collations::get)
            UniqueIndex(named, texts.any { "_ci" in it }, texts.any { "_ai_ci" in it }).takeIf { whole }
        }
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

    // The columns of each index that holds for every row.
    private fun columns(found: ResultSet): Collection<List<String>> {
        val indexes = LinkedHashMap<String, MutableList<String>>()
        val partial = HashSet<String>()
        while (found.next()) {
            val name = found.getString("INDEX_NAME")
            val column = found.getString("COLUMN_NAME")
            if (name != null && column != null) {
                indexes.getOrPut(name) { mutableListOf() } += plain(column)
                if (isPartial(found.getString("FILTER_CONDITION").orEmpty().lowercase())) partial += name
            }
        }
        return indexes.filterKeys { it !in partial }.values
    }

    private fun isPartial(condition: String): Boolean = condition.isNotEmpty() && "is not null" !in condition && "deleted" !in condition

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
