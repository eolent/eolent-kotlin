package com.eolentislabs.eolent.cli.db

/** The columns of the list of an imported entity, where the report does not say them. */
internal object ImportListColumns {
    private const val COUNT = 4
    private const val LONG_TEXT = 500
    private val CODE_NAMES = setOf("code", "codigo")
    private val SHOWN_USES = setOf("field", "readOnly", "reference")

    /**
     * The columns after the one that names the record: a code of the record, then in turn a reference with a name, a code or
     * state, an amount and a date. The rules of eolent-dotnet.
     */
    fun of(
        report: ImportReport,
        entity: ReportEntity,
    ): List<String> {
        val own = (listOf(entity.root) + entity.requiredParts).flatMap { report.table(it)?.columns.orEmpty() }
        val columns =
            (own + entity.optionalParts.flatMap { report.table(it.table)?.columns.orEmpty() }).filter { shown(it, entity) }
        val code = columns.firstOrNull { plain(it) && it.codes == null && isCode(it.property!!) }?.property
        val chosen = turns(code, groups(report, own, columns))
        val rest = columns.filter { plain(it) && it.property !in chosen }.map { it.property!! }
        return chosen + rest.take(COUNT - chosen.size)
    }

    fun isCode(property: String): Boolean = property in CODE_NAMES

    private fun plain(column: ReportColumn): Boolean = column.use != "reference"

    // A long text is no column.
    private fun shown(
        column: ReportColumn,
        entity: ReportEntity,
    ): Boolean =
        column.property != null && column.use in SHOWN_USES && column.timestamp?.let { it.confirmed == false } != false &&
            column.property != entity.displayField &&
            !(column.type == "string" && plain(column) && column.codes == null && (column.length ?: Int.MAX_VALUE) > LONG_TEXT)

    private fun groups(
        report: ImportReport,
        own: List<ReportColumn>,
        columns: List<ReportColumn>,
    ): List<List<String>> {
        val dates = columns.filter { plain(it) && it.type in setOf("date", "datetime") }.map { it.property!! }
        val created = own.any { column -> column.timestamp?.let { it.role == "createdAt" && it.confirmed != false } == true }
        val codes =
            columns
                .filter { plain(it) && it.codes != null }
                .sortedWith(compareByDescending<ReportColumn> { isState(it.property!!) }.thenByDescending { it.codes!!.size })
        val amounts =
            columns
                .filter { plain(it) && it.codes == null && it.type == "decimal" }
                .sortedByDescending { it.property!!.contains("total", ignoreCase = true) }
        return listOf(
            columns.filter { !plain(it) && named(report, it) }.map { it.property!! },
            codes.map { it.property!! },
            amounts.map { it.property!! },
            if (dates.isEmpty() && created) listOf("createdAt") else dates,
        )
    }

    // One of each group in turn; the result holds the code first and then each group's picks together.
    private fun turns(
        code: String?,
        groups: List<List<String>>,
    ): List<String> {
        val order =
            (0 until COUNT)
                .flatMap { turn -> groups.indices.filter { groups[it].size > turn }.map { it to groups[it][turn] } }
                .take(if (code == null) COUNT else COUNT - 1)
        return listOfNotNull(code) + order.sortedBy { it.first }.map { it.second }
    }

    // Whether a reference shows a name on the screens.
    private fun named(
        report: ImportReport,
        column: ReportColumn,
    ): Boolean {
        val to = column.references ?: return false
        return to.module != null ||
            report.entities.any { entity ->
                entity.root == to.table && (
                    entity.displayField != null || report
                        .table(entity.root)
                        ?.key
                        ?.shown
                        ?.answer == "yes"
                )
            }
    }

    private fun isState(property: String): Boolean =
        listOf("status", "state", "situacao").any { property.contains(it, ignoreCase = true) } ||
            property.equals("estado", ignoreCase = true)
}
