package com.eolentislabs.eolent.cli.db

import java.util.Locale

/** What `q` of an imported list searches besides what names the record, as eolent-dotnet chooses it. */
internal object ImportSearch {
    /** A table of this many rows is large enough to say that a search reads all of it. */
    const val LARGE = 100_000L

    private val NUMBERS =
        "CODE CODIGO NUMBER NUMERO SKU BARCODE EAN REFERENCE REFERENCIA".split(" ").toSet()

    // A number of a person, of their money or one that lets somebody in is never searched unless the owner says so.
    private val PERSONAL =
        (
            "CPF CNPJ SSN SIN NIF NIN PESEL RG CNH IBAN PIN OTP PASSPORT PASSAPORTE CARD CARTAO ACCOUNT CONTA BANK BANCO " +
                "CREDIT SOCIAL SECURITY INSURANCE NATIONAL PERSONAL BIRTH TAX VAT IDENTITY IDENTIDADE ID DOCUMENT DOCUMENTO " +
                "LICENSE LICENCE PHONE TELEFONE CELULAR MOBILE ACCESS VERIFICATION PASSWORD SENHA SECRET TOKEN RECOVERY INVITE"
        ).split(" ").toSet()

    /** The report's own, else the columns shown in the list that are a code or a number by their name, or unique alone. */
    fun columns(
        report: ImportReport,
        entity: ReportEntity,
    ): List<String> {
        entity.searchBy?.let { chosen -> return chosen.distinct().filter { it != entity.displayField } }
        val shown = entity.columns ?: ImportListColumns.of(report, entity)
        return entity
            .allTables()
            .mapNotNull { report.table(it) }
            .flatMap { table -> table.columns.filter { isText(it, entity, shown) && isKey(table, it) } }
            .map { it.property!! }
            .distinct()
    }

    /** The searched columns of large tables that no index starts with. */
    fun readInFull(report: ImportReport): List<String> =
        report.entities
            .flatMap { entity ->
                (columns(report, entity) + listOfNotNull(entity.displayField)).flatMap { name ->
                    entity
                        .allTables()
                        .mapNotNull { report.table(it) }
                        .filter { it.rows >= LARGE }
                        .flatMap { table -> unindexed(table, name, entity.name) }
                }
            }.distinct()

    private fun unindexed(
        table: ReportTable,
        name: String,
        entity: String,
    ): List<String> =
        table.columns
            .filter { it.property == name && table.indexed?.contains(it.column) != true }
            .map {
                val about = if (table.rowsExact) "" else "about "
                "${table.table}.${it.column} ($entity, $about${table.rows} rows)"
            }

    private fun isText(
        column: ReportColumn,
        entity: ReportEntity,
        shown: List<String>,
    ): Boolean =
        column.property != null && column.property != entity.displayField && column.property in shown &&
            column.use in setOf("field", "readOnly") && column.type == "string" && column.codes == null

    private fun isKey(
        table: ReportTable,
        column: ReportColumn,
    ): Boolean {
        val names = words(column.property!!) + words(column.column)
        if (names.any { it in PERSONAL }) return false
        return words(column.property!!).any { it in NUMBERS } ||
            table.unique?.any { it.size == 1 && it.first() == column.column } == true
    }

    // The words of a property or column name, in upper case: codigo_barras and codigoBarras are codigo and barras.
    private fun words(name: String): List<String> {
        fun starts(i: Int) =
            name[i] == '_' || (name[i].isUpperCase() && !name[i - 1].isUpperCase()) || (name[i].isDigit() && !name[i - 1].isDigit())
        val bounds = listOf(0) + (1 until name.length).filter(::starts) + name.length
        return bounds
            .zipWithNext { from, to -> name.substring(from, to).trim('_') }
            .filter { it.isNotEmpty() }
            .map { it.uppercase(Locale.ROOT) }
    }
}
