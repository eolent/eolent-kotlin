package com.eolentislabs.eolent.cli.db

import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException

/**
 * Reads one schema of an existing database. It only reads: every statement is a SELECT (and the settings of the
 * session), in a session that the database holds read-only, with a statement timeout and a lock timeout. Of the rows it
 * reads counts, whether a few conditions hold, and the distinct values of columns that can hold only short codes (never
 * a column that looks like a name, an address, an e-mail address, free text, a secret, or who did something).
 */
@Suppress("TooManyFunctions") // What the two readers share.
internal abstract class SchemaReader(
    protected val connection: Connection,
    protected val schema: String,
    /** A table that the database estimates to hold this many rows or more is not read through. */
    protected val exactCountBelow: Long = EXACT_COUNT_BELOW,
) {
    abstract fun read(): DbSchema

    protected abstract fun quote(name: String): String

    /** Runs what reads after [read] as that did. */
    protected open fun readOnly(work: () -> Unit) = work()

    /** Counts, for columns said to hold the key of a table without a foreign key, the rows that name no row of it. */
    fun countMissingTargets(
        result: DbSchema,
        references: List<MissingTarget>,
    ) = readOnly {
        references.forEach { countMissing(result, it) }
    }

    private fun countMissing(
        result: DbSchema,
        reference: MissingTarget,
    ) {
        val table = result.tables.single { it.name == reference.table }
        val target = result.tables.single { it.name == reference.target }
        val name = "${reference.table}.${reference.column}"
        // Where policies hide rows of the target, a hidden row would look like a missing one; where they hide rows that
        // refer to it, the count would be too low.
        val hidden =
            listOf(table, target)
                .filter { it.rowSecurity }
                .map { it.name }
                .distinct()
                .joinToString(" and ")
        if (hidden.isNotEmpty() || tooLarge(table) || tooLarge(target)) {
            val cause = if (hidden.isNotEmpty()) "row-level security may hide rows of $hidden" else "too many rows to read through"
            val why = "$cause, so its rows that name no row of ${target.name} were not counted"
            result.unchecked += DbNote(table.name, "$name: $why")
            return
        }
        val column = "r." + quote(reference.column)
        val sql =
            "SELECT COUNT(*) FROM ${table(table.name)} AS r WHERE $column IS NOT NULL AND NOT EXISTS " +
                "(SELECT 1 FROM ${table(target.name)} AS c WHERE c.${quote(target.primaryKey[0])} = $column)"
        if (!attempt { result.missingTargets[reference] = count(sql) }) {
            result.unchecked += DbNote(table.name, "$name: its rows that name no row of ${target.name} could not be counted")
        }
    }

    /** Runs a query that may fail without ending the reading: false when it did. */
    protected abstract fun attempt(work: () -> Unit): Boolean

    /** The SQL of a code column's value, so that values that differ only in case stay apart. */
    protected open fun codeValue(expression: String): String = expression

    protected fun table(name: String): String = quote(schema) + "." + quote(name)

    protected fun execute(sql: String) {
        connection.createStatement().use { it.execute(sql) }
    }

    protected fun <T> query(
        sql: String,
        vararg parameters: String,
        map: (ResultSet) -> T,
    ): List<T> =
        connection.prepareStatement(sql).use { statement: PreparedStatement ->
            statement.queryTimeout = CLIENT_TIMEOUT_SECONDS
            parameters.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(map(rows)) }
            }
        }

    protected fun count(sql: String): Long = query(sql) { it.getLong(1) }.single()

    protected fun exists(
        table: String,
        condition: String,
    ): Boolean = query("SELECT 1 FROM ${table(table)} WHERE $condition LIMIT 1") { true }.isNotEmpty()

    /** Counts, codes and the facts about shared keys, once the catalogue has been read. */
    protected fun readRows(result: DbSchema) {
        val readable = result.tables.filter { it.unsupported == null }
        readable.filterNot(::tooLarge).forEach { table ->
            val counted =
                attempt {
                    val visible = count("SELECT COUNT(*) FROM " + table(table.name))
                    // Under row-level security the count is of the visible rows only; the estimate is of all of them.
                    table.rows = if (table.rowSecurity) maxOf(table.rows, visible) else visible
                    table.rowsExact = !table.rowSecurity
                }
            if (!counted) {
                result.notes += DbNote(table.name, "${table.name}: the rows could not be counted")
                table.rows = maxOf(table.rows, 0)
            }
        }
        readable.forEach { table -> table.columns.filter { canHoldCodes(table, it) }.forEach { readCodes(result, table, it) } }
        readSharedKeys(result)
        readVerboseNames(result)
    }

    // Django writes the name of each model into its permissions ("Can add itens venda"): the words of a table name that
    // joins them.
    private fun readVerboseNames(result: DbSchema) {
        val tables = result.tables.associateBy { it.name }
        if ("django_content_type" !in tables || "auth_permission" !in tables) return
        val sql =
            "SELECT c.app_label, c.model, p.name FROM ${table("django_content_type")} c " +
                "JOIN ${table("auth_permission")} p ON p.content_type_id = c.id WHERE p.codename = CONCAT('add_', c.model)"
        attempt {
            query(sql) { Triple(it.getString("app_label"), it.getString("model"), it.getString("name")) }.forEach { (app, model, name) ->
                if (name.startsWith(CAN_ADD)) tables["${app}_$model"]?.verboseName = name.removePrefix(CAN_ADD)
            }
        }
    }

    protected fun tooLarge(table: DbTable): Boolean = table.rows >= exactCountBelow

    private fun canHoldCodes(
        table: DbTable,
        column: DbColumn,
    ): Boolean =
        column.codes == null &&
            column.baseType in TEXT_CODE_TYPES &&
            !column.computed &&
            column.name !in table.primaryKey &&
            table.foreignKeys.none { column.name in it.columns } &&
            table.uniques.none { column.name in it.columns } &&
            !Sensitive.looksPersonalOrSecret(column.name) &&
            (column.length in 1..MAX_CODE_LENGTH || codesOfCheck(table, column) != null)

    private fun readCodes(
        result: DbSchema,
        table: DbTable,
        column: DbColumn,
    ) {
        codesOfCheck(table, column)?.let {
            column.codes = it
            return
        }
        val name = quote(column.name)
        val sample = "SELECT ${codeValue(name)} AS v FROM ${table(table.name)} WHERE $name IS NOT NULL LIMIT $CODE_SAMPLE"
        val sql = "SELECT v, COUNT(*) AS n FROM ($sample) AS s GROUP BY v LIMIT ${MAX_CODES + 1}"
        var values = emptyList<Pair<String, Long>>()
        if (!attempt { values = query(sql) { it.getString(1).trimEnd() to it.getLong(2) } }) {
            result.notes += DbNote(table.name, "${table.name}.${column.name}: its codes could not be read")
            return
        }
        // Codes repeat. A column whose values are mostly different (a plate, initials, a number) is not listed: a value
        // of it could name a person.
        if (values.size in 1..MAX_CODES && values.sumOf { it.second } >= values.size * 2 && values.all { CODE_VALUE.matches(it.first) }) {
            column.codes = values.map { it.first }.distinct().sorted()
        }
    }

    private fun readSharedKeys(result: DbSchema) {
        val tables = result.tables.filter { it.unsupported == null && it.primaryKey.size == 1 }.associateBy { it.name }
        tables.values.forEach { child ->
            val link =
                child.foreignKeys.find { key ->
                    key.schema == schema &&
                        key.columns == child.primaryKey &&
                        key.table != child.name &&
                        tables[key.table]?.primaryKey == key.referencedColumns
                }
            if (link != null) result.sharedKeys += DbSharedKey(child.name, link.table)
        }

        fun key(table: String) = quote(tables.getValue(table).primaryKey[0])

        result.sharedKeys
            .map { it.parent }
            .distinct()
            .filter { parent -> result.sharedKeys.none { it.child == parent } }
            .forEach { parent ->
                val children = result.sharedKeys.filter { it.parent == parent }.map { it.child }
                if ((children + parent).any { tooLarge(tables.getValue(it)) }) {
                    val left = children.joinToString(", ")
                    result.unchecked +=
                        DbNote(parent, "$parent: too many rows to read through, so its rows without a row in $left were not counted")
                    return@forEach
                }
                val none =
                    result.sharedKeys.filter { it.parent == parent }.joinToString(" AND ") {
                        "NOT EXISTS (SELECT 1 FROM ${table(it.child)} AS c WHERE c.${key(it.child)} = r.${key(parent)})"
                    }
                attempt { result.rowsWithoutPart[parent] = count("SELECT COUNT(*) FROM ${table(parent)} AS r WHERE $none") }
            }

        result.sharedKeys.forEach { shared -> readSeenWith(result, tables, shared) }
    }

    // Which codes of the root the rows of a child go with: what helps the owner say what chooses a part.
    private fun readSeenWith(
        result: DbSchema,
        tables: Map<String, DbTable>,
        shared: DbSharedKey,
    ) {
        var root = shared.parent
        for (step in result.sharedKeys.indices) root = result.sharedKeys.find { it.child == root }?.parent ?: break
        val coded = tables.getValue(root).columns.filter { it.codes != null }
        if (coded.isNotEmpty() && (tooLarge(tables.getValue(root)) || tooLarge(tables.getValue(shared.child)))) {
            val values = coded.joinToString(", ") { "$root.${it.name}" }
            result.unchecked +=
                DbNote(
                    shared.child,
                    "${shared.child}: too many rows to read through, so it was not looked up which values of $values its rows go with",
                )
            return
        }
        val rootKey = quote(tables.getValue(root).primaryKey[0])
        val childKey = quote(tables.getValue(shared.child).primaryKey[0])
        coded.forEach { column ->
            val value = codeValue("r." + quote(column.name))
            val sql =
                "SELECT $value, COUNT(*) FROM ${table(root)} AS r INNER JOIN ${table(shared.child)} AS c " +
                    "ON c.$childKey = r.$rootKey WHERE r.${quote(column.name)} IS NOT NULL GROUP BY $value"
            attempt {
                val counts = query(sql) { it.getString(1).trimEnd() to it.getLong(2) }
                // Only codes already listed: any other value of the column stays unread.
                shared.seenWith[column.name] =
                    counts.filter { it.first in column.codes.orEmpty() }.associateTo(sortedMapOf()) { it.first to it.second }
            }
        }
    }

    protected fun failed(work: () -> Unit): SQLException? =
        try {
            work()
            null
        } catch (exception: SQLException) {
            exception
        }

    companion object {
        private const val CAN_ADD = "Can add "

        /** The longest code and the most distinct codes a column may hold to be listed. */
        const val MAX_CODE_LENGTH = 10
        const val MAX_CODES = 12

        /** The most rows looked at when the codes of a column are collected. */
        const val CODE_SAMPLE = 100_000

        /** A table that the database estimates to hold more is not read through: the estimate is reported. */
        const val EXACT_COUNT_BELOW = 2_000_000L

        private const val CLIENT_TIMEOUT_SECONDS = 60

        private val TEXT_CODE_TYPES = setOf("varchar", "bpchar", "char")
        private val CODE_VALUE = Regex("^[A-Za-z0-9_+.-]{1,10}$")
        private val LITERAL = Regex("N?'((?:[^']|'')*)'")
        private val NOT_A_LIST = Regex("\\b(NOT|LIKE|AND|BETWEEN)\\b|<|>|!=", RegexOption.IGNORE_CASE)

        /** The list of a check such as `status IN ('new', 'paid')`, in either database's spelling of it; null for any other check. */
        fun codesOfCheck(
            table: DbTable,
            column: DbColumn,
        ): List<String>? =
            table.checks
                .filter { it.columns == listOf(column.name) && !NOT_A_LIST.containsMatchIn(LITERAL.replace(it.definition, "''")) }
                .map { check ->
                    LITERAL
                        .findAll(check.definition)
                        .map { it.groupValues[1].replace("''", "'") }
                        .distinct()
                        .sorted()
                        .toList()
                }.firstOrNull { values -> values.isNotEmpty() && values.all(CODE_VALUE::matches) }
    }
}
