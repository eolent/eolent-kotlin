package com.eolentislabs.eolent.cli.db

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** The report for a person: what `import/<Module>.import.json` holds, with what still has to be answered first. */
@Suppress("TooManyFunctions") // One function per part of the file, as eolent-dotnet has them.
internal object ImportMarkdown {
    private const val MEGABYTE = 1_048_576.0

    private val LINE_ENDINGS = Regex("\r\n|[\r\n\u000C\u0085\u2028\u2029]")

    /**
     * [forLoad]: for a load into an application of its own (`eolent load add`), where nothing is adopted, so what only an
     * adoption needs is left out.
     */
    fun render(
        report: ImportReport,
        forLoad: Boolean = false,
    ): String =
        buildString {
            header(report, forLoad)
            if (!forLoad) {
                unreachable(report)
                entities(report)
                names(report)
                lists(report)
            }
            tables(report, forLoad)
            if (!forLoad) {
                space(report)
                rest(report)
            }
        }

    private fun StringBuilder.line(text: String = "") {
        append(text).append('\n')
    }

    private fun cell(value: String?): String = value.orEmpty().replace("|", "\\|").replace(LINE_ENDINGS, " ")

    private fun number(value: Long): String = String.format(Locale.ROOT, "%,d", value)

    private fun size(bytes: Long): String = BigDecimal(bytes / MEGABYTE).setScale(1, RoundingMode.HALF_UP).toPlainString() + " MB"

    private fun StringBuilder.header(
        report: ImportReport,
        forLoad: Boolean,
    ) {
        val django = if (report.django) ", a Django application" else ""
        val driver = report.driver?.let { " (driver `$it`)" }.orEmpty()
        line("# Import report of the module ${report.module}")
        line()
        val command = if (forLoad) "eolent db import --for-load" else "eolent db import"
        line(
            "${report.database} ${report.serverVersion}$driver, schema `${report.schema}`$django. Written by `$command`: do not " +
                "edit this file, edit `${report.module}.import.json` beside it; a repeated import keeps your changes. Nothing in " +
                "the database was changed.",
        )
        line()
        line("## To answer")
        line()
        val open = open(report, forLoad)
        open.forEach { line("- $it") }
        if (open.isEmpty()) line("Nothing is open.")
        line()
    }

    private fun StringBuilder.unreachable(report: ImportReport) {
        val left = ImportModel.unreachable(report)
        val entities = report.problems.filter(ImportPlanner::isLeftOut)
        if (left.isEmpty() && entities.isEmpty()) return
        line("## Left out of the module")
        line()
        entities.forEach { line("- $it. Nothing is generated for it.") }
        left.forEach {
            line(
                "- ${it.column} refers to the table ${it.table}, which has no entity: the module has no property for it. " +
                    "Import that table, or leave it so.",
            )
        }
        line()
    }

    private fun StringBuilder.entities(report: ImportReport) {
        line("## Entities")
        line()
        line(
            "Every entity is read-only until writing is switched on for it (`writing.enabled`), after two answers: does the other " +
                "application's code keep other data up to date from these tables (balances, stock, totals)? Has it stopped writing " +
                "them? **It does not check the version: a form opened there before a change here and saved after it overwrites that " +
                "change without a word. One program should write a table at a time.** Changes the other application makes are not " +
                "shown in the audit log.",
        )
        line()
        line("| Entity | Tables | Writing | Delete | Shown by | Note |")
        line("|---|---|---|---|---|---|")
        report.entities.forEach { entity ->
            val tables =
                (listOf(entity.root) + entity.requiredParts).joinToString(" + ") +
                    entity.optionalParts.joinToString("") { "; ${it.table} when ${it.chosenBy ?: "?"} = ${it.value ?: "?"}" }
            val writing =
                when {
                    entity.rootOnly -> "never"
                    entity.writing.enabled -> "on"
                    else -> "off"
                }
            val delete = if (entity.delete) "on" else "off"
            line(
                "| ${entity.name} (${entity.plural}) | ${cell(tables)} | $writing | $delete | ${named(report, entity)} | " +
                    "${cell(entity.note)} |",
            )
        }
        line()
    }

    private fun StringBuilder.names(report: ImportReport) {
        line("## Names on the screens")
        line()
        line(
            "The screens call the entities and fields what `labels` in the report says, and the report proposes it: what " +
                "Django calls a model, a short comment on a column, else the words of the name. Read them over and correct " +
                "them there, in one place, before `--generate`: `labels.entities.<Entity>.one` and `many`, and " +
                "`labels.fields.<table>.<column>`. A label is any text in your language, such as `Itens de venda`; it changes " +
                "no name of the API. **Nothing is translated.** `labels.language` is `en` or `other`: with `other` no plural " +
                "is made, and `many` is the same as `one` until you write it. Where a record is named by a short code of its " +
                "identifier, set `entities[].displayField` to a text of it, or answer `key.shown` with yes where people use " +
                "its number.",
        )
        line()
        line("Language of the names: `${report.labels?.language ?: ImportLabels.ENGLISH}`.")
        line()
        line("| Entity | One | Many | A record is named by |")
        line("|---|---|---|---|")
        report.entities.forEach {
            val by = named(report, it).ifEmpty { "a short code of its identifier" }
            val said = report.labels?.entities?.get(it.name)
            line("| ${it.name} (${it.plural}) | ${cell(said?.one.orEmpty())} | ${cell(said?.many.orEmpty())} | ${cell(by)} |")
        }
        line()
    }

    private fun StringBuilder.lists(report: ImportReport) {
        line("## Lists")
        line()
        line(
            "The columns of each list after the one that names the record (chosen for you: a code of the record, then references " +
                "with a name, codes and states, amounts and dates; to change them write `entities[].columns`, a list of property " +
                "names and `createdAt` in your order), and what the list is sorted and filtered by besides the identifier " +
                "(`entities[].sortBy` and `filterBy`: property names, `createdAt`, `updatedAt`). A list is sorted only by a value that " +
                "every record has, not by a column that may be empty. The screens filter only by " +
                "columns that they show. `q` searches the text that names a record, or its number, and the columns under " +
                "Searched (chosen for you: text columns of the list that are a code or a number by their name or unique alone, " +
                "never a number of a person; a column with a list of values is never searched, filter by it; to change them " +
                "write `entities[].searchBy`, a list of property names). A search for a part " +
                "of a text reads every row, also with an ordinary index. What is typed goes into the address of the request, " +
                "which servers log.",
        )
        line()
        line("| Entity | Columns | Sorted by | Filtered by | Searched |")
        line("|---|---|---|---|---|")
        report.entities.forEach {
            val columns = it.columns ?: ImportListColumns.of(report, it)
            val named = named(report, it).takeIf(String::isNotEmpty)
            val searched = (listOfNotNull(named) + ImportSearch.columns(report, it)).distinct()
            line(
                "| ${it.name} | ${cell(columns.joinToString())} | ${cell(it.sortBy.orEmpty().joinToString())} | " +
                    "${cell(it.filterBy.orEmpty().joinToString())} | ${cell(searched.joinToString())} |",
            )
        }
        searchedInFull(report)
        val unindexed = unindexed(report)
        if (unindexed.isNotEmpty()) {
            line()
            line(
                "No index of the database starts with these columns, so sorting or filtering by them reads the whole table. Eolent " +
                    "adds no index to a table of another application; add one yourself where the table is large:",
            )
            line()
            unindexed.forEach { line("- $it") }
        }
        line()
    }

    private fun StringBuilder.searchedInFull(report: ImportReport) {
        val scanned = ImportSearch.readInFull(report)
        if (scanned.isEmpty()) return
        line()
        line(
            "These searched columns are in large tables and no index starts with them, so every search reads all of their table. " +
                "Take a column out with `searchBy`, or add an index that serves a search for a part of a text:",
        )
        line()
        scanned.forEach { line("- $it") }
    }

    // The columns behind sortBy and filterBy that no index starts with: of each name, the first such column.
    private fun unindexed(report: ImportReport): List<String> =
        report.entities
            .flatMap { entity ->
                val tables = listOf(entity.root) + entity.requiredParts + entity.optionalParts.map { it.table }
                (entity.sortBy.orEmpty() + entity.filterBy.orEmpty()).flatMap { name ->
                    tables
                        .mapNotNull { report.table(it) }
                        .flatMap { table ->
                            table.columns
                                .filter { it.property == name || it.timestamp?.role == name }
                                .filter { table.indexed?.contains(it.column) != true }
                                .map { "${table.table}.${it.column} (${entity.name})" }
                        }.take(1)
                }
            }.distinct()

    private fun StringBuilder.tables(
        report: ImportReport,
        forLoad: Boolean,
    ) {
        line("## Tables")
        report.tables.forEach { table ->
            line()
            line("### ${table.table}")
            line()
            if (table.decision != ImportReport.IMPORT) {
                line("Skipped: ${table.reason.orEmpty()}.")
                return@forEach
            }
            val estimate = if (table.rowsExact) "" else " (estimate)"
            val without =
                table.rowsWithoutPart
                    ?.takeIf { it > 0 }
                    ?.let { " ${number(it)} rows have no part: only the entity over the root shows them." }
                    .orEmpty()
            val triggers = table.triggers?.let { " Triggers: ${it.joinToString(", ")}." }.orEmpty()
            val engine = table.engine?.let { " Engine: $it, without transactions." }.orEmpty()
            val adoption =
                if (forLoad) "" else " Identifier: ${table.adoption!!.identifier}. Version: ${table.adoption!!.version}."
            line("${number(table.rows)} rows$estimate, ${size(table.bytes)}.$adoption$without$triggers$engine")
            line()
            line("| Column | Type | Use | Field | Remark |")
            line("|---|---|---|---|---|")
            table.columns.forEach { column ->
                val nullable = if (column.nullable) ", null" else ""
                val field = column.property?.let { "$it: ${column.type.orEmpty()}" }.orEmpty()
                line(
                    "| ${cell(column.column)} | ${cell(column.databaseType)}$nullable | ${column.use} | ${cell(field)} | " +
                        "${cell(remarks(column, forLoad).joinToString("; "))} |",
                )
            }
        }
        // With nothing after the tables, the file ends with the last of them, as eolent-dotnet writes it.
        if (!forLoad) line()
    }

    private fun StringBuilder.space(report: ImportReport) {
        line("## Space")
        line()
        line("${report.space.note} About **${size(report.space.extraBytes)}**.")
        line()
        report.space.tables.forEach {
            line("- ${it.table}: ${number(it.rows)} rows, ${size(it.bytes)} now, about ${size(it.extraBytes)} more")
        }
        line()
    }

    private fun StringBuilder.rest(report: ImportReport) {
        val own = if (report.database == DbKind.MYSQL.provider) "database" else "schema"
        line("## Grants")
        line()
        line(
            "Whole tables, never single columns. `eolent_app` stands for the application's own database user, which is not the " +
                "user that runs the adoption script. Create it first, run these statements as a user that may grant them, then give " +
                "the application that user: its own tables go into the $own `eolent`.",
        )
        line()
        line("```sql")
        report.grants.forEach { line(it) }
        line("```")
        line()
        line("## Risks to the other application")
        line()
        report.risks.forEach { line("- $it") }
        report.compatibility.filter { it.why != null }.forEach {
            line(
                "- Answered for you, `compatibility.${it.id}` is `${it.answer.orEmpty()}`: ${it.why} " +
                    "Change the answer in the JSON file if it is not so here.",
            )
        }
    }

    @Suppress("CyclomaticComplexMethod") // One function per part of the file, as eolent-dotnet has them.
    private fun remarks(
        column: ReportColumn,
        forLoad: Boolean,
    ): List<String> =
        buildList {
            column.reason?.let { add(it) }
            column.references?.let { reference ->
                add("refers to ${reference.table}" + reference.module?.let { " of the module $it" }.orEmpty())
                if (reference.enforced != true) {
                    add("no enforced foreign key: optional in the API, and a row that names a missing record shows no value")
                }
            }
            column.declaredReference?.takeIf { it.answer == "yes" }?.let { declared ->
                val missing =
                    declared.rowsWithoutTarget
                        ?.takeIf { it > 0 }
                        ?.let { "; rows without a target: $it" }
                        .orEmpty()
                add("declared, not held by the database$missing")
            }
            if (column.confirmName) add("confirm the name (abbreviation)")
            column.zone?.let { add("time without a zone, $it") }
            column.codes?.let { codes -> add("codes: " + codes.joinToString(", ") { "${it.value} = ${it.name ?: "?"}" }) }
            column.timestamp?.let {
                val confirmed =
                    when (it.confirmed) {
                        null -> "not confirmed"
                        true -> "confirmed"
                        false -> "no"
                    }
                add("${it.role}? $confirmed")
            }
            column.required?.takeUnless { forLoad }?.let { required ->
                val lead = if (required.needed) "required without a default: " else "the other application may set it on every save: "
                add(lead + (required.answer?.let { it + required.value?.let { value -> " $value" }.orEmpty() } ?: "not answered"))
            }
        }

    // What names a record of an entity: a field, else the number that people use.
    private fun named(
        report: ImportReport,
        entity: ReportEntity,
    ): String =
        entity.displayField
            ?: report
                .table(entity.root)
                ?.key
                ?.shown
                ?.takeIf { it.answer == "yes" }
                ?.property
                .orEmpty()

    private fun shownKey(table: ReportTable): String? {
        val key = table.key ?: return null
        val shown = key.shown?.takeIf { it.answer == null } ?: return null
        return "${table.table}.${key.column}: do people use this key as a number (an order number)? Answer `key.shown.answer` of " +
            "the table with yes or no; without an answer the key stays on the server. After yes every record shows it as the " +
            "read-only property `${shown.property}`, which names the record and can be searched, sorted and filtered by. A " +
            "running number tells whoever reads it how many records there are."
    }

    private fun open(
        report: ImportReport,
        forLoad: Boolean,
    ): List<String> =
        buildList {
            addAll(report.problems.filterNot(ImportPlanner::isLeftOut))
            report.compatibility.filter { !forLoad && it.answer == null }.forEach {
                add("`compatibility.${it.id}` (safe or breaks): ${it.question}")
            }
            report.tables.filter { it.decision == ImportReport.IMPORT }.forEach { table ->
                if (!forLoad) shownKey(table)?.let(::add)
                table.columns.forEach { column ->
                    // Both are about writing beside the other application, which a load does not do.
                    if (!forLoad) addAll(writingQuestions(table.table, column))
                    column.declaredReference?.takeIf { it.answer == null }?.let { declared ->
                        val missing =
                            declared.rowsWithoutTarget
                                ?.takeIf { it > 0 }
                                ?.let { " Rows that name no row of it: $it." }
                                .orEmpty()
                        add(
                            "${table.table}.${column.column}: does it hold the key of a row of `${declared.table}`, without a foreign " +
                                "key that says so? Answer `declaredReference.answer` with yes or no.$missing",
                        )
                    }
                    val unnamed = column.codes.orEmpty().filter { it.name == null }
                    if (unnamed.isNotEmpty()) {
                        add(
                            "${table.table}.${column.column}: name the codes ${unnamed.joinToString(", ") { it.value }} " +
                                "(each name one PascalCase word, as SaoPaulo)",
                        )
                    }
                }
            }
        }

    private fun writingQuestions(
        table: String,
        column: ReportColumn,
    ): List<String> =
        buildList {
            column.timestamp?.takeIf { it.confirmed == null }?.let {
                val what = if (it.role == "createdAt") "create" else "change"
                add("$table.${column.column}: is it the time of $what (timestamp.confirmed: true or false)?")
            }
            if (column.required?.let { it.needed && it.answer == null } == true && column.use != "key") {
                add(
                    "$table.${column.column}: where does its value come from on create (request, fixed, " +
                        "timeOfCreate, timeOfChange)? Needed to switch writing on.",
                )
            }
        }
}
