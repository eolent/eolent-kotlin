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
    /** The properties whose columns are compared without the spaces at the end. */
    val ignoreTrailing: Set<String>,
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
    private val NO_ACCENTS = Regex("""_(ai|general|general_mysql500|unicode|unicode_520)_ci$""")

    fun read(
        persister: AbstractEntityPersister,
        connection: Connection,
    ): TableUniques {
        val properties = properties(persister)
        val mysql = connection.metaData.databaseProductName.startsWith("MySQL", ignoreCase = true)
        val table = tableName(persister.tableName, mysql)
        val collations = if (mysql) collations(connection, table) else emptyMap()
        val schema = if (mysql) null else connection.schema
        val indexes =
            connection.metaData.getIndexInfo(connection.catalog, schema, table, true, false).use(::columns)

        fun comparing(how: (String) -> Boolean): Set<String> =
            collations
                .filterValues(how)
                .keys
                .mapNotNull(properties::get)
                .toSet()
        val padded = if (mysql) padded(connection, table) else fixedWidth(connection, schema, table)
        return TableUniques(
            indexes.mapNotNull { (columns, deletedLeftOut) ->
                val named = columns.mapNotNull(properties::get)
                val whole = named.size == columns.size && persister.identifierPropertyName !in named
                UniqueIndex(named, deletedLeftOut).takeIf { whole }
            },
            comparing { "_ci" in it },
            comparing(::ignoresAccents),
            padded.mapNotNull(properties::get).toSet(),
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

    /**
     * Whether a MySQL collation compares without accents. One of a language, such as `utf8mb4_czech_ci`, keeps some
     * letters of that language apart, so its name is not read as one that does.
     */
    fun ignoresAccents(collation: String): Boolean = NO_ACCENTS.containsMatchIn(collation)

    /** The name under which the database keeps a table: unquoted, PostgreSQL folds it to lower case. */
    fun tableName(
        mapped: String,
        mysql: Boolean,
    ): String {
        val last = mapped.substringAfterLast('.')
        val name = last.trim('"', '`')
        return if (mysql || name != last) name else name.lowercase()
    }

    // MySQL: the columns whose collation pads with spaces when it compares.
    private fun padded(
        connection: Connection,
        table: String,
    ): List<String> =
        connection
            .prepareStatement(
                "select c.column_name from information_schema.columns c join information_schema.collations o " +
                    "on o.collation_name = c.collation_name " +
                    "where c.table_schema = database() and c.table_name = ? and o.pad_attribute = 'PAD SPACE'",
            ).use { statement ->
                statement.setString(1, table)
                statement.executeQuery().use { found ->
                    buildList { while (found.next()) add(plain(found.getString(1))) }
                }
            }

    // PostgreSQL: a column of a fixed width is read back padded, and compared without the padding.
    private fun fixedWidth(
        connection: Connection,
        schema: String?,
        table: String,
    ): List<String> =
        connection.metaData.getColumns(connection.catalog, schema, table, null).use { found ->
            buildList {
                while (found.next()) {
                    if (found.getString("TYPE_NAME") == "bpchar") add(plain(found.getString("COLUMN_NAME")))
                }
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
