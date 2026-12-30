package com.eolentislabs.eolent.cli.db

/**
 * What only a MySQL database brings to the report, each said to the owner in one plain sentence. It uses the fields the
 * report has (a column's `reason`, the lists `risks` and `problems`), so the format stays the one of both tools.
 */
internal object MySqlReport {
    private const val MOST_NAMED = 12
    private val SHOWN = setOf("field", "readOnly")

    /** What to add to "the type X is not supported". */
    fun unsupported(column: DbColumn): String =
        when {
            column.baseType == "set" -> ": one column holds several of its values at once"
            column.overflowsLong -> ": it holds numbers above ${Long.MAX_VALUE}"
            else -> ""
        }

    /** The remark on a column that is shown but is not quite what its type says. */
    fun remark(
        column: DbColumn,
        type: String?,
    ): String? =
        when {
            column.zeroDates -> {
                "holds zero dates such as '0000-00-00', which are no dates: those rows cannot be shown until the dates are " +
                    "NULL or real ones"
            }

            column.otherThanYesNo -> {
                "${column.type} is MySQL's yes/no, but this column holds other numbers too, so it is shown as a number"
            }

            type == "guid" -> {
                "binary(16), shown as a UUID with the bytes in their order; if the application swaps them " +
                    "(UUID_TO_BIN(x, 1)), the text differs from the one it shows"
            }

            else -> {
                null
            }
        }

    fun problems(
        report: ImportReport,
        schema: DbSchema,
    ): List<String> =
        imported(report, schema).flatMap { (entry, table) ->
            table.columns
                .filter { column -> column.zeroDates && entry.columns.any { it.column == column.name && it.use != ImportReport.SKIP } }
                .map {
                    "${table.name}.${it.name} holds zero dates such as '0000-00-00': the owner of the other application makes " +
                        "them NULL or real dates, or leaves the column out (use: skip)"
                }
        }

    // An enum whose values the report names.
    private fun listsItsValues(column: DbColumn): Boolean = column.baseType == "enum" && column.codes != null

    @Suppress("LongMethod")
    fun risks(
        report: ImportReport,
        schema: DbSchema,
    ): List<String> {
        if (schema.kind != DbKind.MYSQL) return emptyList()
        val imported = imported(report, schema)

        fun columns(test: (DbColumn) -> Boolean) =
            imported.flatMap { (_, table) -> table.columns.filter(test).map { "${table.name}.${it.name}" } }

        val risks = mutableListOf<String>()
        risks +=
            "In MySQL a schema is a database: this report reads the database `${schema.schema}` only, and a foreign key into " +
            "another database is not followed."

        fun say(
            names: List<String>,
            sentence: (String) -> String,
        ) {
            if (names.isEmpty()) return
            val more = names.size - MOST_NAMED
            risks += sentence(names.take(MOST_NAMED).joinToString(", ") + if (more > 0) " and $more more" else "")
        }

        say(schema.tables.filter { it.engine != null && it.unsupported == null }.map { "${it.name} (${it.engine})" }) {
            "Stored without transactions and foreign keys, so read-only here, and links between them are not known: $it."
        }
        say(columns { (it.baseType == "tinyint1" || it.baseType == "bit1") && !it.otherThanYesNo }) {
            "tinyint(1) and bit(1) are MySQL's yes/no and are shown so where every row holds 0 or 1: $it."
        }
        // Only where the number is shown: a key that stays inside the database is not the owner's concern.
        say(shown(imported) { it.unsigned && it.baseType in setOf("int", "bigint") }) {
            "Unsigned numbers are read as larger whole numbers, and the database refuses a negative value that a request sends: $it."
        }
        say(columns(::listsItsValues)) {
            "An enum column takes only the values of its list, which are its codes: name them: $it."
        }
        say(columns { it.baseType == "datetime" }) {
            "datetime holds no time zone and is read in the configured zone (UTC by default), while timestamp is kept in UTC " +
                "by MySQL itself: check which zone the application writes: $it."
        }
        say(ignoringCase(imported)) {
            "These keys are compared without regard to case (and, with _ai in the collation, to accents), so that 'abc' and " +
                "'ABC' are one and the same value: $it."
        }
        say(
            schema.tables
                .filter { it.primaryKey.isEmpty() && it.unsupported == null }
                .map { it.name },
        ) {
            "Without a primary key one row cannot be told from another: the owner adds one before these can be imported: $it."
        }
        say(
            schema.tables
                .map { it.name }
                .groupBy { it.lowercase() }
                .values
                .filter { it.size > 1 }
                .flatten(),
        ) {
            "These names differ only in upper and lower case: a server that ignores case (on Windows or macOS) cannot hold " +
                "both: $it."
        }
        say(imported.filter { it.first.triggers != null }.map { it.second.name }) {
            "These tables have triggers. They can be written: what a trigger refuses with SIGNAL answers 409. The key of a new " +
                "row is read back only from AUTO_INCREMENT, so a trigger that gives that key itself makes creating fail, with " +
                "nothing written: $it."
        }
        val prefix = Naming.commonPrefix(imported.map { it.second.name }, 2)
        if (prefix != null && !report.django) {
            risks +=
                "Every imported table starts with `$prefix`, which the entity names leave out: a prefix often means that several " +
                "applications share one database, so check that all these tables are meant (--tables)."
        }
        if (!report.django) {
            say(undeclared(imported)) {
                "Named like the key of another record, but the database declares no foreign key, so it is shown as the other " +
                    "application's number and not as a link: $it."
            }
        }
        return risks
    }

    private fun imported(
        report: ImportReport,
        schema: DbSchema,
    ): List<Pair<ReportTable, DbTable>> =
        schema.tables.sortedBy { it.name }.mapNotNull { table ->
            report.table(table.name)?.takeIf { it.decision == ImportReport.IMPORT }?.let { it to table }
        }

    private fun shown(
        imported: List<Pair<ReportTable, DbTable>>,
        test: (DbColumn) -> Boolean,
    ): List<String> =
        imported.flatMap { (entry, table) ->
            table.columns
                .filter { column -> test(column) && entry.columns.any { it.column == column.name && it.use in SHOWN } }
                .map { "${table.name}.${it.name}" }
        }

    // Text keys and unique columns whose collation ends in _ci.
    private fun ignoringCase(imported: List<Pair<ReportTable, DbTable>>): List<String> =
        imported.flatMap { (_, table) ->
            val keys = table.primaryKey + table.uniques.flatMap { it.columns }
            table.columns
                .filter { it.name in keys && it.collation?.endsWith("_ci") == true }
                .map { "${table.name}.${it.name}" }
        }

    private fun undeclared(imported: List<Pair<ReportTable, DbTable>>): List<String> =
        imported.flatMap { (entry, table) ->
            entry.columns
                .filter { column ->
                    val words = Naming.words(column.column)
                    column.use == "field" && column.type in setOf("int", "long") && words.size > 1 && words.last() == "id"
                }.map { "${table.name}.${it.column}" }
        }
}
