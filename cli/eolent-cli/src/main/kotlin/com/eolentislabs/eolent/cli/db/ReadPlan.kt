package com.eolentislabs.eolent.cli.db

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Reads one schema and plans the report of [module] over it, with what the folder of the reports says of the tables that
 * other modules import. `db import` writes that report; `db adopt` compares it with the one on disk.
 */
internal class ReadPlan(
    private val folder: Path,
    private val module: String,
) {
    @Suppress("LongParameterList") // What a plan is made of; all but the first three are of `db import`.
    fun read(
        connection: Connection,
        kind: DbKind,
        named: String?,
        driver: String? = null,
        chosen: List<String>? = null,
        description: ImportDescription? = null,
        // `db adopt`: only these tables, those of them that are still there.
        only: List<String>? = null,
        // The merge changes the earlier report it is given, so each plan reads it anew.
        previous: () -> ImportReport?,
    ): Pair<DbSchema, ImportReport> {
        val reader = readerFor(kind, connection, named)
        val schema = reader.read()
        schema.driver = driver
        val taken = chosen ?: only?.filter { name -> schema.tables.any { it.name == name } }
        val input = { PlanInput(module, schema, taken, previous(), description, earlier(schema), modules()) }
        // A first plan says which columns are asked about or declared; their rows without a target are then counted.
        reader.countMissingTargets(schema, DeclaredReferences.toCount(ImportPlanner.plan(input())))
        return schema to ImportPlanner.plan(input())
    }

    private fun readerFor(
        kind: DbKind,
        connection: Connection,
        named: String?,
    ): SchemaReader =
        when (kind) {
            DbKind.POSTGRESQL -> {
                PostgreSqlSchemaReader(connection, named ?: "public")
            }

            DbKind.MYSQL -> {
                val database =
                    named ?: DbConnections.database(connection)
                        ?: throw ImportException("name the database in the connection string, or give --schema")
                MySqlSchemaReader(connection, database)
            }
        }

    // The modules that have a report.
    private fun modules(): Set<String> {
        if (!folder.isDirectory()) return emptySet()
        return Files.list(folder).use { all ->
            all
                .map { it.name }
                .filter { it.endsWith(".import.json") }
                .map { it.removeSuffix(".import.json") }
                .toList()
                .toSet()
        }
    }

    /**
     * The tables that the reports of other modules import from the same database, by their name in this schema
     * (`schema.table` for another schema).
     */
    private fun earlier(schema: DbSchema): Map<String, EarlierTable> {
        val tables = linkedMapOf<String, EarlierTable>()
        if (!folder.isDirectory()) return tables
        val files = Files.list(folder).use { all -> all.filter { it.name.endsWith(".import.json") }.toList() }
        files.sortedBy { it.toString() }.forEach { file ->
            val report = ReportJson.read(file.readText(), file.toString())
            if (report.module == module || report.database != schema.kind.provider) return@forEach
            report.tables.filter { it.decision == ImportReport.IMPORT }.forEach { table ->
                val name = if (report.schema == schema.schema) table.table else report.schema + "." + table.table
                tables.putIfAbsent(name, EarlierTable(report.module, entityOf(report, table.table)?.name, table.key?.column))
            }
        }
        return tables
    }

    // The entity whose rows are exactly this table's: the one that ends there, or, for a root, the one over it alone or
    // without a required part. A table without one is imported all the same, and cannot be referred to.
    private fun entityOf(
        report: ImportReport,
        table: String,
    ): ReportEntity? {
        val usable = report.usable()
        return usable.find { it.requiredParts.lastOrNull() == table }
            ?: usable.find { it.root == table && it.rootOnly }
            ?: usable.find { it.root == table && it.requiredParts.isEmpty() }
    }
}
