package com.eolentislabs.eolent.cli.db

/** A whole-number key that people use as a number (hub ADR 0018, decision 21). */
internal object ImportShownKeys {
    private val TAKEN = setOf("id", "key", "version", "createdAt", "updatedAt")
    private val NAME = Regex("[a-z][A-Za-z0-9]*")
    private val WHOLE = setOf("int", "long")

    /** Where the key is a whole number and no field names a record, the owner is asked; an answer stands. */
    fun settle(report: ImportReport) {
        val roots = report.usable().groupBy { it.root }
        report.tables.filter { it.decision == ImportReport.IMPORT }.forEach { table ->
            val key = table.key ?: return@forEach
            if (key.shown?.answer != null) return@forEach
            val entities = roots[table.table]
            val asked = key.type in WHOLE && entities != null && entities.all { it.displayField == null }
            key.shown = if (asked) key.shown ?: ReportShownKey() else null
        }
        check(report)
    }

    /** Refuses an answer about a shown key that nothing can be made of. */
    fun check(report: ImportReport) {
        val entities = report.usable()
        report.tables.filter { it.decision == ImportReport.IMPORT }.forEach { table ->
            val key = table.key ?: return@forEach
            val shown = key.shown ?: return@forEach
            if (shown.answer == null || shown.answer == "no") return@forEach
            val taken =
                entities
                    .filter { it.root == table.table }
                    .flatMap { it.allTables() }
                    .flatMap { report.table(it)?.columns.orEmpty() }
                    .any { it.property == shown.property }
            val wrong =
                when {
                    shown.answer != "yes" -> {
                        "key.shown.answer is yes, no or null, not \"${shown.answer}\""
                    }

                    key.type !in WHOLE -> {
                        "key.shown is for a key that is a whole number; the key ${key.column} is not one"
                    }

                    taken || shown.property in TAKEN || !NAME.matches(shown.property) -> {
                        "key.shown.property is a name in camelCase that no other property of the record has, not \"${shown.property}\""
                    }

                    else -> {
                        return@forEach
                    }
                }
            throw ImportException("${table.table}: $wrong")
        }
    }
}
