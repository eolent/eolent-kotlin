package com.eolentislabs.eolent.cli.db

/** One thing the database has now and had not before, or the other way round; a stop: the generated code no longer works. */
internal class SchemaChange(
    val stop: Boolean,
    val what: String,
    val means: String,
)

/**
 * What changed in the tables between two import reports of a module: tables, columns, keys, references and unique
 * constraints, as the database has them (what the owner answered is not a change of the schema). Against the report the
 * module was generated from, a change under what a generated entity uses can be a stop; without generated code nothing is.
 */
internal object SchemaChanges {
    private val READ = setOf("field", "readOnly", "reference", "key", "version")

    fun compare(
        before: ImportReport,
        after: ImportReport,
        generated: Boolean,
        importedOnly: Boolean = false,
    ): List<SchemaChange> {
        val looked = { table: ReportTable -> !importedOnly || imported(table.table, before, after) }
        val entities = if (generated) before.usable() else emptyList()
        val nothing = if (generated) "nothing that is generated uses it" else "nothing is generated yet"
        val changes = mutableListOf<SchemaChange>()
        before.tables.filter { after.table(it.table) == null && looked(it) }.forEach { old ->
            val used = entities.filter { old.table in it.allTables() }.joinToString { it.name }
            val means = if (used.isEmpty()) nothing else "the generated $used reads it and fails"
            changes += SchemaChange(used.isNotEmpty(), "table ${old.table} removed", means)
        }
        after.tables.filter(looked).forEach { table ->
            val old = before.table(table.table)
            if (old == null) {
                val imported = table.decision == ImportReport.IMPORT
                val means = if (imported) "`--generate` adds what the report proposes for it" else "it is left out: ${table.reason}"
                changes += SchemaChange(false, "table ${table.table} new", means)
            } else if (old.decision == ImportReport.IMPORT && table.decision != ImportReport.IMPORT) {
                changes += leftOut(table, entities, nothing)
            } else if (old.columns.isNotEmpty() && table.columns.isNotEmpty()) {
                // A table that is left out may have no columns in the report, so there is nothing to compare.
                val of = entities.filter { table.table in it.allTables() }
                changes +=
                    TableChanges(
                        old,
                        table,
                        used = of.joinToString { it.name },
                        writing = of.filter { it.writing.enabled }.joinToString { it.name },
                        nothing = nothing,
                    ).all()
            }
        }
        return changes
    }

    // What a script of the module changes: only the tables it imports, not the others of the same database.
    private fun imported(
        table: String,
        vararg reports: ImportReport,
    ): Boolean = reports.any { it.table(table)?.decision == ImportReport.IMPORT }

    // A table that the report no longer imports: --tables, the owner's decision, or what it lacks now.
    private fun leftOut(
        table: ReportTable,
        entities: List<ReportEntity>,
        nothing: String,
    ): SchemaChange {
        val used = entities.filter { table.table in it.allTables() }.joinToString { it.name }
        val means = if (used.isEmpty()) nothing else "`--generate` removes the generated $used"
        return SchemaChange(used.isNotEmpty(), "table ${table.table} is left out now: ${table.reason}", means)
    }

    /** The changes as lines, the stops first. */
    fun lines(changes: List<SchemaChange>): String =
        changes.sortedByDescending { it.stop }.joinToString("") { "- ${if (it.stop) "STOP: " else ""}${it.what}: ${it.means}\n" }

    @Suppress("TooManyFunctions") // One function per thing that can change.
    private class TableChanges(
        val old: ReportTable,
        val table: ReportTable,
        val used: String,
        val writing: String,
        val nothing: String,
    ) {
        val changes = mutableListOf<SchemaChange>()

        fun all(): List<SchemaChange> {
            key()
            old.columns.filter { was -> table.columns.none { it.column == was.column } }.forEach { removed(it) }
            table.columns.forEach { column ->
                val was = old.columns.find { it.column == column.column }
                if (was == null) added(column) else changed(was, column)
            }
            unique()
            return changes
        }

        private fun add(
            stop: Boolean,
            what: String,
            means: String,
        ) {
            changes += SchemaChange(stop, what, means)
        }

        private fun key() {
            // A table that is left out need not have its key in the report.
            if (table.decision != ImportReport.IMPORT) return
            if (old.key?.column == table.key?.column && old.key?.databaseType == table.key?.databaseType) return
            val means = if (used.isEmpty()) nothing else "the generated $used addresses its records by the old key"
            add(used.isNotEmpty(), "key of ${table.table} changed from ${named(old)} to ${named(table)}", means)
        }

        private fun named(of: ReportTable): String = of.key?.let { "${it.column} (${it.databaseType})" } ?: "none"

        private fun removed(column: ReportColumn) {
            val uses = used.isNotEmpty() && column.use in READ
            val means = if (uses) "the generated $used uses it and fails" else nothing
            add(uses, "column ${table.table}.${column.column} removed", means)
        }

        private fun added(column: ReportColumn) {
            val name = "column ${table.table}.${column.column} new"
            if (!column.nullable && column.default == null && writing.isNotEmpty()) {
                add(true, "$name, required and without a default", "a create of $writing fails: the generated code gives it no value")
            } else {
                val required = if (column.nullable) "nullable" else "required"
                val means = "the generated code does not have it until `--generate` is run again"
                add(false, "$name, $required (${column.databaseType})", means)
            }
        }

        private fun changed(
            was: ReportColumn,
            column: ReportColumn,
        ) {
            val name = "${table.table}.${column.column}"
            val read = used.isNotEmpty() && was.use in READ
            type(was, column, name, read)
            if (was.nullable != column.nullable) {
                if (column.nullable) {
                    val means = if (read) "the generated $used expects a value and cannot read a NULL" else nothing
                    add(read, "column $name became nullable", means)
                } else {
                    val means = if (read) "a write without it is now refused by the database" else nothing
                    add(false, "column $name became required", means)
                }
            }
            defaults(was, column, name)
            reference(was, column, name, read)
        }

        private fun type(
            was: ReportColumn,
            column: ReportColumn,
            name: String,
            read: Boolean,
        ) {
            if (was.databaseType == column.databaseType) return
            // Another class of the value breaks the reading; a longer or shorter text of the same class does not.
            val kind = was.type != column.type || (was.type == null && base(was) != base(column))
            val other = kind || (column.length ?: Int.MAX_VALUE) < (was.length ?: Int.MAX_VALUE)
            val means =
                when {
                    !read -> nothing
                    other -> "the generated $used has the old type"
                    else -> "the generated $used still reads it; its limits are the old ones until `--generate` is run again"
                }
            add(read && other, "column $name changed from ${was.databaseType} to ${column.databaseType}", means)
        }

        private fun base(column: ReportColumn) = column.databaseType.substringBefore('(')

        private fun defaults(
            was: ReportColumn,
            column: ReportColumn,
            name: String,
        ) {
            if (was.default == column.default) return
            val lost = !column.nullable && column.default == null && writing.isNotEmpty() && was.use !in READ
            val how =
                when {
                    column.default == null -> "lost its default"
                    was.default == null -> "got a default"
                    else -> "has another default"
                }
            val means =
                if (lost) "a create of $writing fails: the database no longer fills it" else "no change of the generated code is needed"
            add(lost, "column $name $how", means)
        }

        private fun reference(
            was: ReportColumn,
            column: ReportColumn,
            name: String,
            read: Boolean,
        ) {
            val from = was.references?.table
            val to = column.references?.table
            if (from == to) return
            val moved = read && from != null && to != null
            val how =
                when {
                    to == null -> "to $from removed"
                    from == null -> "to $to new"
                    else -> "moved from $from to $to"
                }
            val means =
                when {
                    !read -> nothing
                    moved -> "the generated $used names records of the old table"
                    else -> "`--generate` changes the generated property"
                }
            add(moved, "reference of $name $how", means)
        }

        private fun unique() {
            val before =
                old.unique
                    .orEmpty()
                    .map { it.joinToString() }
                    .sorted()
            val after =
                table.unique
                    .orEmpty()
                    .map { it.joinToString() }
                    .sorted()
            (after - before.toSet()).forEach {
                val refused = "a write that repeats a value is now refused by the database"
                val means = if (writing.isEmpty()) "no change of the generated code is needed" else refused
                add(false, "unique constraint new on ${table.table} ($it)", means)
            }
            (before - after.toSet()).forEach {
                add(false, "unique constraint removed from ${table.table} ($it)", "no change of the generated code is needed")
            }
        }
    }
}
