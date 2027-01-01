package com.eolentislabs.eolent.cli.db

/**
 * The references that no foreign key holds (hub ADR 0018, decision 19), and every reference to a table that no entity
 * covers. The rules are those of eolent-dotnet's planner.
 */
internal object DeclaredReferences {
    private const val YES = "yes"
    private const val NO = "no"
    private val SHOWN = setOf("field", "readOnly", "reference")
    private val NOT_DECLARED = setOf("key", "secret", "version")
    private val INTEGERS = setOf("int", "long")

    /**
     * The columns that hold, or may hold, the key of another table: their rows that name no row of it are worth counting.
     * A column that is left out has none: its target may have no key to compare with.
     */
    fun toCount(report: ImportReport): List<MissingTarget> =
        report.tables.filter { it.decision == ImportReport.IMPORT }.flatMap { table ->
            table.columns.filter { it.use != ImportReport.SKIP }.mapNotNull { column ->
                column.declaredReference?.takeIf { it.answer != NO }?.let { MissingTarget(table.table, column.column, it.table) }
            }
        }

    /** What was said of a table that is left out concerns nobody. */
    fun about(
        report: ImportReport,
        notes: List<DbNote>,
    ): List<String> = notes.filter { note -> note.table == null || report.table(note.table)?.decision != ImportReport.SKIP }.map { it.text }

    fun settle(
        report: ImportReport,
        input: PlanInput,
    ): Set<Pair<String, String>> {
        val context = Context(report, input)
        report.tables.filter { it.decision == ImportReport.IMPORT }.forEach { table ->
            val found = input.schema.tables.first { it.name == table.table }
            table.columns.forEach { context.settle(found, it) }
        }
        report.entities
            .filter { it.displayField != null && it.displayField in context.removed }
            .forEach { it.displayField = ImportPlanner.displayField(report, it) }
        return context.unheld
    }

    private class Context(
        private val report: ImportReport,
        private val input: PlanInput,
    ) {
        private val schema = input.schema
        private val covered = report.usable().flatMap { it.allTables() }.toSet()
        val removed = mutableSetOf<String>()

        /** The columns that are left out because no entity covers the table they refer to: table and property. */
        val unheld = mutableSetOf<Pair<String, String>>()

        // What a reference to a table would say; null when nothing can refer to it.
        private fun to(name: String): ReportReference? {
            val earlier = input.earlier[name]
            return when {
                earlier != null -> earlier.entity?.let { ReportReference(name, earlier.module, it) }
                name in covered -> ReportReference(name)
                else -> null
            }
        }

        private fun keyType(name: String): String? =
            schema.tables
                .find { it.name == name && it.primaryKey.size == 1 && it.unsupported == null }
                ?.let { ImportPlanner.fieldType(schema.kind, it.column(it.primaryKey[0])!!) }

        private fun fits(
            column: String?,
            table: String,
        ): Boolean {
            val key = keyType(table) ?: return false
            return column == key || (column in INTEGERS && key in INTEGERS)
        }

        fun settle(
            table: DbTable,
            column: ReportColumn,
        ) {
            val read = table.column(column.column)!!
            val name = "${table.name}.${column.column}"
            val prefix = ImportPlanner.columnPrefix(table)
            val answer = column.declaredReference?.answer
            if (answer != null && answer != YES && answer != NO) {
                throw ImportException("$name: declaredReference.answer is yes, no or null, not \"$answer\"")
            }

            val link = table.foreignKeys.find { column.column in it.columns }
            when {
                link != null -> {
                    if (answer == YES && column.declaredReference!!.table != link.table) {
                        throw ImportException(
                            "$name has a foreign key to ${link.table}, so the reference comes from it: remove its declaredReference",
                        )
                    }
                    column.declaredReference = null
                }

                answer == YES -> {
                    declare(name, read, column, prefix)
                }

                answer == null -> {
                    ask(table, read, column)
                }
            }

            column.declaredReference?.let {
                it.rowsWithoutTarget = schema.missingTargets[MissingTarget(table.name, column.column, it.table)]
            }
            column.references?.takeIf { column.use == "reference" && uncovered(it) }?.let {
                column.property?.let { property -> unheld += table.name to property }
                leaveOut(
                    column,
                    prefix,
                    "foreign key to ${it.table}: it refers to a table that is not imported (import that table too to get a " +
                        "reference); its value is the other application's key and is not shown",
                )
            }
        }

        // A reference to a table of this module that no entity covers.
        private fun uncovered(reference: ReportReference): Boolean = reference.module == null && reference.table !in covered

        private fun declare(
            name: String,
            read: DbColumn,
            column: ReportColumn,
            prefix: String?,
        ) {
            val target = column.declaredReference!!.table
            val shown = column.use in SHOWN
            val reference = to(target)
            val why =
                when {
                    column.use in NOT_DECLARED -> {
                        "$name has use \"${column.use}\" and cannot hold a declared reference: remove its declaredReference"
                    }

                    schema.tables.none { it.name == target } -> {
                        "$name: declaredReference names the table \"$target\", which the schema does not have"
                    }

                    reference != null && !fits(ImportPlanner.fieldType(schema.kind, read), target) -> {
                        "$name cannot refer to $target: its type ${read.type} does not fit the key of that table"
                    }

                    else -> {
                        null
                    }
                }
            if (why != null) throw ImportException(why)
            if (!shown) return
            if (reference == null) {
                // A table an earlier module holds cannot be imported again, so that module is named instead.
                val holder = input.earlier[target]
                val why =
                    if (holder == null) {
                        "$target is not imported (import that table too to get a reference)"
                    } else {
                        "the module ${holder.module} has no entity over every row of that table"
                    }
                leaveOut(
                    column,
                    prefix,
                    "the reference to $target is declared, but $why; its value is the other application's key and is not shown",
                )
            } else {
                refer(column, reference, prefix)
            }
        }

        // The owner may have written the table without an answer; else the name may suggest one.
        private fun ask(
            table: DbTable,
            read: DbColumn,
            column: ReportColumn,
        ) {
            val written = column.declaredReference?.table
            column.declaredReference = null
            if (column.use != "field" && column.use != "readOnly") return
            val type = ImportPlanner.fieldType(schema.kind, read)
            val possible = { name: String -> to(name) != null && fits(type, name) }
            val target = written?.takeIf(possible) ?: suggest(table, column.column, possible)
            column.declaredReference = target?.let { ReportDeclaredReference(it) }
        }

        // A column such as customer_id, id_customer or customerid and a table of customers: the one such table.
        private fun suggest(
            table: DbTable,
            column: String,
            possible: (String) -> Boolean,
        ): String? {
            val words = Naming.words(column)
            val flat = words.joinToString("")
            val stems =
                listOfNotNull(
                    flat.removeSuffix("id").takeIf { flat.endsWith("id") },
                    words.drop(1).joinToString("").takeIf { words.size > 1 && words[0] == "id" },
                )
            val imported = report.tables.filter { it.decision == ImportReport.IMPORT }.map { it.table }
            val prefix = if (report.django) null else Naming.commonPrefix(imported, 2)

            fun entity(name: String) = Naming.entity(if (report.django) name.substringAfter('_') else name, prefix, singular = true)

            val targets =
                schema.tables
                    .map { it.name }
                    .filter { name -> stems.any { it.equals(entity(name), ignoreCase = true) } && possible(name) }
            return targets.singleOrNull()?.takeUnless { it == table.name && column in table.primaryKey }
        }

        private fun leaveOut(
            column: ReportColumn,
            prefix: String?,
            reason: String,
        ) {
            column.property?.let {
                removed += it
                // A name the owner gave is kept for when the table is imported again.
                if (it == ImportPlanner.propertyName(column.column, prefix, false) ||
                    it == ImportPlanner.propertyName(column.column, prefix, true)
                ) {
                    column.property = null
                }
            }
            column.use = ImportReport.SKIP
            column.reason = reason
            column.references = null
            column.type = null
            column.length = null
            column.precision = null
            column.scale = null
            column.zone = null
            column.confirmName = false
            column.codes = null
            column.timestamp = null
        }

        private fun refer(
            column: ReportColumn,
            reference: ReportReference,
            prefix: String?,
        ) {
            // A name the owner gave stays.
            val property = column.property
            if (property == null || property == ImportPlanner.propertyName(column.column, prefix, false)) {
                property?.let { removed += it }
                column.property = ImportPlanner.propertyName(column.column, prefix, true)
            }
            column.use = "reference"
            column.reason = null
            column.references = reference
            column.type = "guid"
            column.length = null
            column.precision = null
            column.scale = null
            column.zone = null
            column.codes = null
            column.timestamp = null
            column.confirmName = Naming.needsConfirmation(column.column)
        }
    }
}
