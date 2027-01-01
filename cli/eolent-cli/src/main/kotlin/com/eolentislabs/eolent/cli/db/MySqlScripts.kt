package com.eolentislabs.eolent.cli.db

/**
 * The MySQL statements. MySQL has no block with a condition and no transaction around a change of a table, so a change
 * that depends on what is there is chosen by `IF` and run as a prepared statement: no stored routine is made, and
 * `CREATE ROUTINE` is not needed. Every change stands alone, checks first, and never blocks writes.
 */
@Suppress("TooManyFunctions") // The statements of one database stay in one place.
internal class MySqlScripts(
    private val schema: DbSchema,
    private val module: String,
) {
    fun session(): List<ScriptStep> =
        listOf(
            ScriptStep("names are read as UTF-8", "SET NAMES utf8mb4;"),
            ScriptStep(
                "strict values, and no backslash escapes in the texts below",
                "SET SESSION sql_mode = 'STRICT_ALL_TABLES,NO_BACKSLASH_ESCAPES';",
            ),
            ScriptStep(
                "wait a second at most for a table in use, so that nobody queues behind the script for longer",
                "SET SESSION lock_wait_timeout = 1;",
            ),
            ScriptStep("wait a few seconds at most for a row in use", "SET SESSION innodb_lock_wait_timeout = 5;"),
            ScriptStep(
                "lock only the rows that are changed (the binary log must be in row format, the default)",
                "SET SESSION transaction_isolation = 'READ-COMMITTED';",
            ),
        )

    // In statement format a replica would make its own random values, also for the other application's inserts.
    fun binaryLog(): ScriptStep =
        stopIf(
            "stop when the binary log is in statement format, in which a replica would get other identifiers",
            "@@global.log_bin = 1 AND @@global.binlog_format = 'STATEMENT'",
            "set binlog_format to ROW or MIXED",
        )

    fun longTransactions(): ScriptStep {
        val grantee = "CONCAT('''', REPLACE(CURRENT_USER(), '@', '''@'''), '''')"
        val may =
            "EXISTS (SELECT 1 FROM information_schema.user_privileges WHERE privilege_type = 'PROCESS' AND grantee = $grantee)"
        val list =
            "SELECT trx_mysql_thread_id AS long_transaction_of_process, trx_started AS open_since FROM " +
                "information_schema.innodb_trx WHERE trx_started < NOW() - INTERVAL 5 SECOND"
        val cannot = "SELECT 'long transactions could not be listed (PROCESS is needed)' AS note"
        return ScriptStep(
            "list long transactions, which make the statements below wait",
            prepared("IF($may, ${literal(list)}, ${literal(cannot)})"),
        )
    }

    fun addVersion(name: String): List<ScriptStep> {
        val add =
            "ALTER TABLE ${table(name)} ADD COLUMN ${AdoptionMarks.VERSION} timestamp(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) " +
                "ON UPDATE CURRENT_TIMESTAMP(6) COMMENT ${mark()}, "
        return listOf(
            ScriptStep(
                "$name: add eolent_version, marked as added here",
                prepared("IF(NOT ${has(name, AdoptionMarks.VERSION)}, CONCAT(${literal(add)}, ${algorithm(name)}), 'DO 0')"),
            ),
            stopUnless(
                "$name: stop at an eolent_version that this adoption did not add",
                marked(name, AdoptionMarks.VERSION),
                "$name.eolent_version was not added here",
            ),
        )
    }

    fun adopt(entry: ReportTable): List<ScriptStep> {
        val name = entry.table
        val table = table(name)
        val index = quote(AdoptionMarks.indexName(DbKind.MYSQL, name))
        val column = AdoptionMarks.IDENTIFIER
        val add = "ALTER TABLE $table ADD COLUMN $column binary(16) NULL COMMENT ${mark()}, "
        val required =
            "ALTER TABLE $table MODIFY COLUMN $column binary(16) NOT NULL DEFAULT ($UUID) COMMENT ${mark()}, $ONLINE"
        val missing = "EXISTS (SELECT 1 FROM $table WHERE $column IS NULL)"
        val first =
            listOf(
                ScriptStep(
                    "$name: add eolent_id, marked as added here",
                    prepared("IF(NOT ${has(name, column)}, CONCAT(${literal(add)}, ${algorithm(name)}), 'DO 0')"),
                ),
                restoreMark(name),
                stopUnless(
                    "$name: stop at an eolent_id that this adoption did not add",
                    marked(name, column),
                    "$name.eolent_id was not added here",
                ),
                change(
                    "$name: give new rows an identifier",
                    "NOT ${has(name, column, "AND column_default IS NOT NULL")}",
                    "ALTER TABLE $table ALTER COLUMN $column SET DEFAULT ($UUID)",
                ),
                // Before the fill, which then finds the rows that are left by it, and locks no others.
                change(
                    "$name: the unique index, built while writes go on",
                    "NOT ${ourIndex(name)}",
                    "CREATE UNIQUE INDEX $index ON $table ($column) ALGORITHM=INPLACE LOCK=NONE",
                ),
            )
        val last =
            listOf(
                stopIf("$name: stop when rows are left without an identifier", missing, "$name has rows left: run it again"),
                change("$name: make eolent_id required (writes go on meanwhile)", has(name, column, "AND is_nullable = 'YES'"), required),
            )
        return first + fill(entry) + last
    }

    fun rollback(
        name: String,
        identifier: Boolean,
        version: Boolean,
    ): List<ScriptStep> =
        buildList {
            val table = table(name)
            if (identifier) {
                val index = AdoptionMarks.indexName(DbKind.MYSQL, name)
                val column = AdoptionMarks.IDENTIFIER
                val other =
                    "EXISTS (SELECT 1 FROM information_schema.statistics WHERE ${of(name)} AND index_name = ${literal(index)}) " +
                        "AND NOT ${ourIndex(name)}"
                val note =
                    "SELECT ${literal("the index $index is not the one this adoption added: it is left as it is")} AS note"
                add(restoreMark(name))
                add(
                    ScriptStep(
                        "$name: name an index of the adoption's name that is not the adoption's",
                        prepared("IF($other, ${literal(note)}, 'DO 0')"),
                    ),
                )
                add(
                    change(
                        "$name: drop the unique index that the adoption added",
                        "${ourIndex(name)} AND ${marked(name, column)}",
                        "ALTER TABLE $table DROP INDEX ${quote(index)}, $ONLINE",
                    ),
                )
                add(drop(name, column))
            }
            if (version) add(drop(name, AdoptionMarks.VERSION))
        }

    private fun drop(
        name: String,
        column: String,
    ): ScriptStep =
        change(
            "$name: drop $column, if this adoption added it",
            marked(name, column),
            // Rebuilt, not instant: MySQL counts instant changes of a table and refuses them after 64.
            "ALTER TABLE ${table(name)} DROP COLUMN $column, $ONLINE",
        )

    // MySQL has no loop outside a stored routine, so there is a statement for every batch, and twice as many as the rows
    // need: one that finds nothing costs nothing, and the check after them says when rows are left.
    private fun fill(entry: ReportTable): List<ScriptStep> {
        val batches = entry.rows * 2 / BATCH + 2
        val kept =
            schema.tables
                .first { it.name == entry.table }
                .columns
                .filter { it.changesItself && it.name != AdoptionMarks.VERSION }
                // The other application's time of the last change stays what it was.
                .joinToString("") { ", ${quote(it.name)} = ${quote(it.name)}" }
        val update =
            "UPDATE ${table(entry.table)} SET ${AdoptionMarks.IDENTIFIER} = $UUID$kept WHERE ${AdoptionMarks.IDENTIFIER} " +
                "IS NULL LIMIT $BATCH;"
        return (1..batches).map {
            ScriptStep("${entry.table}: give the existing rows an identifier, $BATCH at a time ($it of $batches)", update)
        }
    }

    // A mark that was lost (a tool that rewrites comments) is put back where the index shows whose column it is.
    private fun restoreMark(name: String): ScriptStep {
        val column = AdoptionMarks.IDENTIFIER
        val start = "ALTER TABLE ${table(name)} MODIFY COLUMN $column binary(16) "
        val read = "FROM information_schema.columns WHERE ${of(name)} AND column_name = ${literal(column)}"
        val nullable = "(SELECT IF(is_nullable = 'NO', 'NOT NULL', 'NULL') $read)"
        val default = "(SELECT IF(column_default IS NULL, '', ${literal(" DEFAULT ($UUID)")}) $read)"
        val end = " COMMENT ${mark()}, LOCK=NONE"
        val condition = "${has(name, column, "AND column_comment = ''")} AND ${ourIndex(name)}"
        return ScriptStep(
            "$name: put the mark back on an eolent_id that has the index of this script",
            prepared("IF($condition, CONCAT(${literal(start)}, $nullable, $default, ${literal(end)}), 'DO 0')"),
        )
    }

    private fun change(
        title: String,
        condition: String,
        statement: String,
    ) = ScriptStep(title, prepared("IF($condition, ${literal(statement)}, 'DO 0')"))

    private fun stopIf(
        title: String,
        condition: String,
        message: String,
    ) = ScriptStep(title, prepared("IF($condition, ${literal(stop(message))}, 'DO 0')"))

    private fun stopUnless(
        title: String,
        condition: String,
        message: String,
    ) = stopIf(title, "NOT $condition", message)

    // A statement that fails, with the reason as the name of the table it does not find.
    private fun stop(message: String): String = "SELECT * FROM " + quote("eolent stop: $message".take(NAME_LIMIT).trimEnd())

    private fun prepared(expression: String): String =
        "SET @eolent_sql = $expression;\n" +
            "PREPARE eolent_statement FROM @eolent_sql;\n" +
            "EXECUTE eolent_statement;\n" +
            "DEALLOCATE PREPARE eolent_statement;"

    // Instant where MySQL can; a compressed table is rebuilt while writes go on.
    private fun algorithm(name: String): String =
        "IF((SELECT row_format FROM information_schema.tables WHERE ${of(name)}) = 'Compressed', " +
            "${literal(ONLINE)}, 'ALGORITHM=INSTANT')"

    private fun of(name: String): String = "table_schema = ${literal(schema.schema)} AND table_name = ${literal(name)}"

    private fun has(
        name: String,
        column: String,
        and: String = "",
    ): String {
        val more = if (and.isEmpty()) "" else " $and"
        return "EXISTS (SELECT 1 FROM information_schema.columns WHERE ${of(name)} AND column_name = ${literal(column)}$more)"
    }

    private fun marked(
        name: String,
        column: String,
    ): String = has(name, column, "AND column_comment = ${mark()}")

    // Whether the index of the adoption's name is the one it makes: unique, on eolent_id and nothing else.
    private fun ourIndex(name: String): String {
        val index = literal(AdoptionMarks.indexName(DbKind.MYSQL, name))
        return "EXISTS (SELECT 1 FROM information_schema.statistics s WHERE s.table_schema = ${literal(schema.schema)} AND " +
            "s.table_name = ${literal(name)} AND s.index_name = $index AND s.column_name = 'eolent_id' AND s.non_unique = 0 " +
            "AND (SELECT COUNT(*) FROM information_schema.statistics x WHERE x.table_schema = s.table_schema AND " +
            "x.table_name = s.table_name AND x.index_name = s.index_name) = 1)"
    }

    private fun mark(): String = literal(AdoptionMarks.COMMENT + module)

    private fun table(name: String): String = quote(schema.schema) + "." + quote(name)

    private fun quote(name: String): String = "`" + name.replace("`", "``") + "`"

    private fun literal(value: String): String = AdoptionScripts.literal(value)

    private companion object {
        // A random UUID (version 4, variant 1): uuid() is of version 1, which can be guessed and holds the server's
        // network address. MySQL makes a new one for every row, of an insert and of an update.
        const val UUID =
            "uuid_to_bin(concat(hex(random_bytes(6)), '4', substr(hex(random_bytes(2)), 2), '8', " +
                "substr(hex(random_bytes(8)), 2)))"
        const val ONLINE = "ALGORITHM=INPLACE, LOCK=NONE"
        const val BATCH = 5000
        const val NAME_LIMIT = 64
    }
}
