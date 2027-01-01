package com.eolentislabs.eolent.cli.db

import java.sql.Connection
import java.sql.ResultSet

/**
 * Reads a MySQL schema (a database) from `information_schema`, in one read-only transaction of a session that the server
 * holds read-only.
 */
@Suppress("TooManyFunctions") // One function for each thing MySQL tells about a table.
internal class MySqlSchemaReader(
    connection: Connection,
    schema: String,
    exactCountBelow: Long = EXACT_COUNT_BELOW,
) : SchemaReader(connection, schema, exactCountBelow) {
    override fun quote(name: String): String = "`" + name.replace("`", "``") + "`"

    // MySQL goes on in a transaction after a statement that failed or ran out of time.
    override fun attempt(work: () -> Unit): Boolean = failed(work) == null

    // Binary, so that values that differ only in case or accents stay apart, whatever the collation says.
    override fun codeValue(expression: String): String = "CAST($expression AS BINARY)"

    override fun read(): DbSchema {
        // SET SESSION TRANSACTION READ ONLY: the server refuses every write of this session.
        connection.isReadOnly = true
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.autoCommit = false
        try {
            execute("SET SESSION max_execution_time = 30000")
            execute("SET SESSION lock_wait_timeout = 2")
            execute("SET SESSION innodb_lock_wait_timeout = 2")
            // The sizes and row estimates of now, not the ones MySQL keeps for a day.
            execute("SET SESSION information_schema_stats_expiry = 0")
            val version = query("SELECT VERSION()") { it.getString(1) }.single()
            if ("MariaDB" in version) throw ImportException("MariaDB is not supported: the import reads PostgreSQL and MySQL")
            val result = DbSchema(DbKind.MYSQL, version.substringBefore('-'), schema)
            if (query("SELECT 1 FROM information_schema.SCHEMATA WHERE SCHEMA_NAME = ?", schema) { true }.isEmpty()) {
                throw ImportException("the server has no database \"$schema\" (or the user may not see it)")
            }
            val tables = readTables(result)
            readColumns(tables)
            readKeys(tables)
            readChecks(tables)
            readTriggers(result, tables)
            readValues(result)
            readRows(result)
            return result
        } finally {
            connection.rollback()
        }
    }

    private fun readTables(result: DbSchema): Map<String, DbTable> {
        val tables = linkedMapOf<String, DbTable>()
        query(TABLES, schema) { row ->
            var index = 0
            val name = row.getString(++index)
            if (row.getString(++index) != "BASE TABLE") {
                result.views += name
                return@query
            }
            val engine = row.getString(++index)
            val table = DbTable(name)
            table.rows = row.getLong(++index)
            table.bytes = row.getLong(++index)
            table.comment = row.getString(++index)?.ifEmpty { null }
            val options = row.getString(++index).orEmpty()
            table.engine = engine?.takeUnless { it.equals("InnoDB", ignoreCase = true) }
            table.unsupported =
                when {
                    engine.equals("FEDERATED", ignoreCase = true) -> "a foreign table"
                    "partitioned" in options -> "a partitioned table"
                    else -> null
                }
            tables[name] = table
            result.tables += table
        }
        return tables
    }

    private fun readColumns(tables: Map<String, DbTable>) {
        query(COLUMNS, schema) { row -> tables[row.getString(1)]?.let { it.columns += column(row) } }
    }

    private fun column(row: ResultSet): DbColumn {
        var index = 1
        val name = row.getString(++index)
        val type = row.getString(++index)
        val dataType = row.getString(++index).lowercase()
        val nullable = row.getString(++index) == "YES"
        val fallback = row.getString(++index)
        val extra = row.getString(++index).orEmpty().lowercase()
        val length = row.getLong(++index).takeUnless { row.wasNull() }
        val precision = row.getInt(++index).takeUnless { row.wasNull() }
        val scale = row.getInt(++index).takeUnless { row.wasNull() }
        val collation = row.getString(++index)
        val comment = row.getString(++index)?.ifEmpty { null }
        val computed = "virtual generated" in extra || "stored generated" in extra
        val lower = type.lowercase()
        val baseType =
            when {
                lower.startsWith("tinyint(1)") -> "tinyint1"
                lower == "bit(1)" -> "bit1"
                else -> dataType
            }
        val column =
            DbColumn(
                name = name,
                type = type,
                baseType = baseType,
                length = length?.takeIf { dataType in SIZED }?.toInt(),
                precision = precision.takeIf { dataType == "decimal" },
                scale = scale.takeIf { dataType == "decimal" },
                nullable = nullable,
                default = fallback.takeUnless { computed },
                identity = "auto_increment" in extra,
                computed = computed,
                comment = comment,
                addedBy = AdoptionMarks.addedBy(name, comment),
            )
        column.changesItself = "on update current_timestamp" in extra
        column.unsigned = "unsigned" in lower
        column.collation = collation
        column.maintained = (dataType == "timestamp" || dataType == "datetime") && MAINTAINED in extra
        // The values of an enum are of its type and not of the rows; those of a column that names a person are not listed either.
        if (dataType == "enum" && !Sensitive.looksPersonalOrSecret(name)) column.codes = enumValues(type)
        return column
    }

    private fun readKeys(tables: Map<String, DbTable>) {
        val indexes = linkedMapOf<Pair<String, String>, MutableList<String?>>()
        query(UNIQUE_INDEXES, schema) { row ->
            indexes.getOrPut(row.getString(1) to row.getString(2)) { mutableListOf() } += row.getString(COLUMN)
        }
        indexes.forEach { (index, columns) ->
            val table = tables[index.first] ?: return@forEach
            // An index over an expression says nothing about a column itself.
            val names = columns.filterNotNull()
            if (names.size != columns.size) return@forEach
            if (index.second == "PRIMARY") table.primaryKey += names else table.uniques += DbUnique(index.second, names, valid = true)
        }
        // The columns a list can be sorted or filtered by without reading the whole table: each one that leads an index.
        query(LEADING_COLUMNS, schema) { it.getString(1) to it.getString(2) }
            .forEach { (table, column) -> tables[table]?.leadingColumns?.add(column) }

        val links = linkedMapOf<Pair<String, String>, MutableList<List<String>>>()
        query(FOREIGN_KEYS, schema) { row ->
            var position = 0
            val key = row.getString(++position) to row.getString(++position)
            links.getOrPut(key) { mutableListOf() } += List(LINK_PARTS) { row.getString(++position) }
        }
        links.forEach { (link, parts) ->
            tables[link.first]?.let { table ->
                table.foreignKeys +=
                    DbForeignKey(link.second, parts.map { it[0] }, parts[0][1], parts[0][2], parts.map { it[PART_REFERENCED] })
            }
        }
    }

    private fun readChecks(tables: Map<String, DbTable>) {
        query(CHECKS, schema) { row ->
            val table = tables[row.getString(1)] ?: return@query
            // MySQL gives a text in a check as _utf8mb4\'new\'.
            val definition = row.getString(CLAUSE).replace(INTRODUCER, "'").replace("\\'", "'")
            val columns =
                IDENTIFIER
                    .findAll(definition.replace(LITERAL, "''"))
                    .map { it.groupValues[1].replace("``", "`") }
                    .mapNotNull { named -> table.columns.find { it.name.equals(named, ignoreCase = true) }?.name }
                    .distinct()
                    .toList()
            table.checks += DbCheck(row.getString(2), definition, columns)
        }
    }

    private fun readTriggers(
        result: DbSchema,
        tables: Map<String, DbTable>,
    ) {
        query(TRIGGERS, schema) { it.getString(1) to it.getString(2) }
            .forEach { (table, trigger) -> tables[table]?.triggers?.add(trigger) }
        // MySQL shows a trigger only to a user with the TRIGGER privilege, and says nothing to others.
        val grants = query("SHOW GRANTS") { it.getString(1).replace("\\_", "_").replace("\\%", "%") }
        val mayRead =
            grants.any { grant ->
                val privileges = grant.substringBefore(" ON ")
                val on = grant.substringAfter(" ON ", "").substringBefore(" TO ")
                ("TRIGGER" in privileges || "ALL PRIVILEGES" in privileges) && (on == "*.*" || on == quote(schema) + ".*")
            }
        if (!mayRead) {
            result.notes +=
                DbNote(
                    null,
                    "triggers may be missing from this report: MySQL shows them only to a user with the TRIGGER privilege. " +
                        "Check them with SHOW TRIGGERS as the owner of the database.",
                )
        }
    }

    // What a type allows and the planner cannot take: only the rows say whether a column does. A table with too many rows
    // is not read through, and the report says which columns were left unchecked.
    private fun readValues(result: DbSchema) {
        result.tables.filter { it.unsupported == null }.forEach { table ->
            table.columns.forEach { column ->
                column.zeroDates = column.baseType in DATES && column.default?.let(ZERO_DATE::containsMatchIn) == true
            }
            val open = table.columns.filter { question(it) != null && !it.zeroDates }
            if (tooLarge(table)) {
                if (open.isNotEmpty()) {
                    val asked = open.joinToString(", ") { "${question(it)} in ${it.name}" }
                    result.unchecked +=
                        DbNote(table.name, "${table.name}: too many rows to read through, so it was not checked for $asked")
                }
                return@forEach
            }
            open.forEach { column ->
                if (!attempt { check(table.name, column) }) {
                    result.notes += DbNote(table.name, "${table.name}.${column.name}: its values could not be checked")
                }
            }
        }
    }

    // What the rows are asked about a column; null when nothing is.
    private fun question(column: DbColumn): String? =
        when {
            column.baseType == "tinyint1" || column.baseType == "bit1" -> "values other than 0 and 1"
            column.baseType == "bigint" && column.unsigned -> "values too large for a signed 64-bit number"
            column.baseType in DATES -> "zero dates"
            else -> null
        }

    private fun check(
        table: String,
        column: DbColumn,
    ) {
        val name = quote(column.name)
        when (column.baseType) {
            "tinyint1", "bit1" -> column.otherThanYesNo = exists(table, "$name NOT IN (0, 1)")
            "bigint" -> column.overflowsLong = exists(table, "$name > ${Long.MAX_VALUE}")
            else -> column.zeroDates = exists(table, ZERO_PATTERNS.joinToString(" OR ") { "CAST($name AS CHAR) LIKE '$it'" })
        }
    }

    private companion object {
        const val TABLES =
            "SELECT TABLE_NAME, TABLE_TYPE, ENGINE, COALESCE(TABLE_ROWS, 0), COALESCE(DATA_LENGTH, 0) + COALESCE(INDEX_LENGTH, 0), " +
                "TABLE_COMMENT, CREATE_OPTIONS FROM information_schema.TABLES WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME"

        const val COLUMNS =
            "SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, DATA_TYPE, IS_NULLABLE, COLUMN_DEFAULT, EXTRA, " +
                "CHARACTER_MAXIMUM_LENGTH, NUMERIC_PRECISION, NUMERIC_SCALE, COLLATION_NAME, COLUMN_COMMENT " +
                "FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = ? ORDER BY TABLE_NAME, ORDINAL_POSITION"
        const val MAINTAINED = "on update current_timestamp(6)"
        val SIZED = setOf("char", "varchar", "binary", "varbinary")
        val DATES = setOf("date", "datetime", "timestamp")

        // A zero year, month or day: '0000-00-00', '2020-00-00', '2020-05-00'.
        val ZERO_PATTERNS = listOf("0000-%", "____-00-%", "____-__-00%")
        val ZERO_DATE = Regex("^(0000-|\\d{4}-00-|\\d{4}-\\d\\d-00)")

        const val UNIQUE_INDEXES =
            "SELECT TABLE_NAME, INDEX_NAME, COLUMN_NAME FROM information_schema.STATISTICS " +
                "WHERE TABLE_SCHEMA = ? AND NON_UNIQUE = 0 ORDER BY TABLE_NAME, INDEX_NAME, SEQ_IN_INDEX"
        const val COLUMN = 3

        // A full-text or spatial index serves neither an order nor an equality.
        const val LEADING_COLUMNS =
            "SELECT TABLE_NAME, COLUMN_NAME FROM information_schema.STATISTICS " +
                "WHERE TABLE_SCHEMA = ? AND SEQ_IN_INDEX = 1 AND COLUMN_NAME IS NOT NULL AND INDEX_TYPE = 'BTREE'"

        const val FOREIGN_KEYS =
            "SELECT TABLE_NAME, CONSTRAINT_NAME, COLUMN_NAME, REFERENCED_TABLE_SCHEMA, REFERENCED_TABLE_NAME, " +
                "REFERENCED_COLUMN_NAME FROM information_schema.KEY_COLUMN_USAGE " +
                "WHERE TABLE_SCHEMA = ? AND REFERENCED_TABLE_NAME IS NOT NULL ORDER BY TABLE_NAME, CONSTRAINT_NAME, ORDINAL_POSITION"
        const val LINK_PARTS = 4
        const val PART_REFERENCED = 3

        const val CHECKS =
            "SELECT t.TABLE_NAME, c.CONSTRAINT_NAME, c.CHECK_CLAUSE FROM information_schema.TABLE_CONSTRAINTS t " +
                "JOIN information_schema.CHECK_CONSTRAINTS c ON c.CONSTRAINT_SCHEMA = t.CONSTRAINT_SCHEMA " +
                "AND c.CONSTRAINT_NAME = t.CONSTRAINT_NAME WHERE t.TABLE_SCHEMA = ? AND t.CONSTRAINT_TYPE = 'CHECK' " +
                "AND t.ENFORCED = 'YES' ORDER BY t.TABLE_NAME, c.CONSTRAINT_NAME"
        const val CLAUSE = 3
        val INTRODUCER = Regex("_[a-z0-9]+\\\\'")
        val LITERAL = Regex("'(?:[^']|'')*'")
        val IDENTIFIER = Regex("`((?:[^`]|``)+)`")

        const val TRIGGERS =
            "SELECT EVENT_OBJECT_TABLE, TRIGGER_NAME FROM information_schema.TRIGGERS WHERE EVENT_OBJECT_SCHEMA = ? " +
                "ORDER BY EVENT_OBJECT_TABLE, TRIGGER_NAME"

        /** The values of `enum('a','b''c')`. */
        fun enumValues(type: String): List<String> =
            Regex("'((?:[^']|'')*)'").findAll(type).map { it.groupValues[1].replace("''", "'") }.toList()
    }
}
