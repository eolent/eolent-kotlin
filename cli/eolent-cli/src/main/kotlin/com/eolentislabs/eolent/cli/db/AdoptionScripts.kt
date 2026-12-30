package com.eolentislabs.eolent.cli.db

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/** One step of a script: its statement, or on MySQL its few statements. */
internal data class ScriptStep(
    val title: String,
    val sql: String,
)

/** The adoption script and the rollback script. The command writes them; a person runs them. */
internal class ScriptSet(
    val adopt: String,
    val rollback: String,
)

/**
 * The scripts add `eolent_id` (and on MySQL `eolent_version`) in the online form, mark what they add, and check what
 * is there before every change, so a script can be run again after a stop at any statement. The rules of what is
 * added, marked, checked and refused are those of eolent-dotnet; [PostgreSqlScripts] writes its text.
 */
internal object AdoptionScripts {
    private val STEP = Regex("(?m)^-- step \\d+: (.*)$")
    private val LINE_END = Regex("\r\n|[\r\n\u000C\u0085\u2028\u2029]")
    private const val POSTGRESQL_OLDEST = 13
    private const val MEGABYTE = 1_048_576.0

    fun generate(
        report: ImportReport,
        schema: DbSchema,
    ): ScriptSet {
        val postgres = schema.kind == DbKind.POSTGRESQL
        if (postgres && major(schema) < POSTGRESQL_OLDEST) {
            throw ImportException("the adoption script needs PostgreSQL $POSTGRESQL_OLDEST or newer (gen_random_uuid)")
        }

        val roots = report.usable().map { it.root }.toSet()
        val targets =
            report
                .usable()
                .flatMap { it.allTables() }
                .distinct()
                .sorted()
                .map { name ->
                    val entry = report.table(name)!!
                    Target(
                        entry,
                        identifier = name in roots && entry.adoption!!.identifier == "add",
                        version = !postgres && entry.adoption!!.version == "add",
                    )
                }
        val identified = targets.filter { it.identifier }
        val versioned = targets.filter { it.version }
        val identifiers = removed(schema, identified) { AdoptionMarks.addedIdentifier(schema.kind, it, report.module) }
        val versions = removed(schema, versioned) { AdoptionMarks.addedVersion(it, report.module) }

        val adopt: List<ScriptStep>
        val rollback: List<ScriptStep>
        if (postgres) {
            val scripts = PostgreSqlScripts(schema, report.module)
            adopt = scripts.session() + scripts.longTransactions() + identified.flatMap { scripts.adopt(it.table) }
            val removals = identifiers.sortedDescending().flatMap { scripts.rollback(it) }
            rollback = if (removals.isEmpty()) removals else scripts.session() + scripts.longTransactions() + removals
        } else {
            val scripts = MySqlScripts(schema, report.module)
            // The version columns first: the fill of the identifiers leaves the other application's own times alone.
            adopt =
                scripts.session() + scripts.binaryLog() + scripts.longTransactions() +
                versioned.flatMap { scripts.addVersion(it.table.table) } +
                identified.flatMap { scripts.adopt(it.table) }
            val removals =
                (identifiers + versions).distinct().sortedDescending().flatMap {
                    scripts.rollback(it, identifier = it in identifiers, version = it in versions)
                }
            rollback = if (removals.isEmpty()) removals else scripts.session() + scripts.longTransactions() + removals
        }

        val rows =
            targets.filter { it.identifier || it.version }.map {
                val estimate = if (it.table.rowsExact) "" else " (estimate)"
                "--   ${plain(it.table.table)}: ${"%,d".format(Locale.US, it.table.rows)} rows$estimate"
            }
        val database = report.database
        return ScriptSet(
            render(report, "Adoption script of the module ${report.module} ($database)", adoptionHeader(report, rows), adopt),
            render(
                report,
                "Rollback of the adoption of the module ${report.module} ($database)",
                rollbackHeader(report, rollback.isEmpty()),
                rollback,
            ),
        )
    }

    /** The steps of a script, as they are to be run one by one. */
    fun parse(script: String): List<ScriptStep> {
        val marks = STEP.findAll(script).toList()
        return marks.mapIndexed { index, mark ->
            val end = marks.getOrNull(index + 1)?.range?.first ?: script.length
            ScriptStep(mark.groupValues[1].trim(), script.substring(mark.range.last + 1, end).trim())
        }
    }

    fun major(schema: DbSchema): Int = schema.serverVersion.takeWhile { it.isDigit() }.toIntOrNull() ?: 0

    fun plain(text: String): String = text.replace(LINE_END, " ")

    fun literal(value: String): String = "'" + value.replace("'", "''") + "'"

    private class Target(
        val table: ReportTable,
        val identifier: Boolean,
        val version: Boolean,
    )

    // What the script is going to add, and whatever carries the mark of an earlier run, whether the report still asks
    // for it or not.
    private fun removed(
        schema: DbSchema,
        planned: List<Target>,
        added: (DbTable) -> Boolean,
    ): List<String> = (planned.map { it.table.table } + schema.tables.filter(added).map { it.name }).distinct()

    private fun render(
        report: ImportReport,
        title: String,
        header: List<String>,
        steps: List<ScriptStep>,
    ): String =
        buildString {
            append("-- ")
                .append(title)
                .append(", schema ")
                .append(plain(report.schema))
                .append('\n')
            append("-- Written by eolent db import, which has not run it. Do not edit: it is written again on the next import.\n")
            header.forEach { append(it).append('\n') }
            steps.forEachIndexed { index, step ->
                append("\n-- step ")
                    .append(index + 1)
                    .append(": ")
                    .append(plain(step.title))
                    .append('\n')
                append(step.sql.replace("\r\n", "\n")).append('\n')
            }
        }

    private fun runLines(database: String): List<String> =
        if (database == DbKind.POSTGRESQL.provider) {
            listOf(
                "--",
                "-- Run it as a user that owns the tables, not as the application's user, statement by statement and NOT " +
                    "inside a transaction",
                "-- (psql -v ON_ERROR_STOP=1 -f <file>; never --single-transaction, never a migration tool that wraps it in one).",
                "-- It can be run again after a stop at any statement.",
            )
        } else {
            listOf(
                "--",
                "-- Run it as a user that may change the tables, not as the application's user, with the mysql client:",
                "--   mysql --host <host> --user <user> --password <database> < <file>   (never --force).",
                "-- The user needs SELECT, INSERT, UPDATE, CREATE, ALTER and INDEX on the tables; no CREATE ROUTINE.",
                "-- The binary log must not be in statement format: a replica would get other identifiers than the source.",
                "-- MySQL has no transaction around a change of a table: every statement stands for itself.",
                "-- It can be run again after a stop at any statement. A statement waits a second for a table that is in use,",
                "-- then the script stops: run it again when the long transactions have ended.",
            )
        }

    private fun adoptionHeader(
        report: ImportReport,
        rows: List<String>,
    ): List<String> =
        buildList {
            add("-- BACK UP FIRST, and try it on a copy of the database with the other application's own tests.")
            addAll(runLines(report.database))
            add("--")
            add(if (rows.isEmpty()) "-- No table needs a column: nothing is changed." else "-- Tables and rows:")
            addAll(rows)
            val needed = BigDecimal(report.space.extraBytes / MEGABYTE).setScale(0, RoundingMode.HALF_UP).toPlainString()
            add(
                "-- Disk space the fill needs: about $needed MB beyond what the tables use now (an estimate; the transaction " +
                    "log comes on top).",
            )
            add("-- The fill writes every row: update triggers fire, and every row gets a new version.")
            val open = report.compatibility.filter { it.answer != "safe" }
            if (open.isNotEmpty()) {
                add("--")
                add("-- NOT ANSWERED, or answered that it breaks the other application (compatibility in the report):")
                open.forEach { add("--   [${it.answer ?: "no answer"}] ${plain(it.question)}") }
            }
        }

    private fun rollbackHeader(
        report: ImportReport,
        nothing: Boolean,
    ): List<String> {
        if (nothing) return listOf("-- Nothing to remove: no table of this report has or gets a column of the adoption.")
        val postgres = report.database == DbKind.POSTGRESQL.provider
        val run =
            runLines(report.database).map {
                // As eolent-dotnet writes it, which has one header for both of its databases.
                if (postgres && it.startsWith("-- (")) "-- (psql -v ON_ERROR_STOP=1 -f <file>, or sqlcmd -I -b -i <file>)." else it
            }
        return listOf("-- Removes what the adoption added to the tables of this report: the identifiers are gone for good.") + run
    }
}
