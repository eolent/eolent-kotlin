package com.eolentislabs.eolent.cli.db

/**
 * What a reference of the report can count on. A foreign key that the database enforces means the record referred to is
 * there; without one, old databases often hold rows that name a record that is gone, so the generator makes such a
 * property optional.
 */
internal object ReferenceEnforcement {
    fun mark(
        report: ImportReport,
        schema: DbSchema,
    ) {
        for (table in report.tables) {
            val read = schema.tables.find { it.name == table.table }
            for (column in table.columns) {
                val reference = column.references ?: continue
                val held = read?.foreignKeys.orEmpty().any { it.enforced && it.columns == listOf(column.column) }
                reference.enforced = if (held) true else null
            }
        }
    }
}
