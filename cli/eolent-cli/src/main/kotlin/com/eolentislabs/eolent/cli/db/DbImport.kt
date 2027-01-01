package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.Args
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * `eolent db import --module <Name>`: reads one schema of an existing database and writes the import report of a module
 * (hub ADR 0018). It never changes the database.
 */
internal class DbImport(
    private val args: Args,
    private val workingDirectory: Path,
    private val environment: HostingEnvironment,
) {
    private val steps = mutableListOf<ReportStep>()

    @Suppress("CyclomaticComplexMethod") // The checks of the command in the order of eolent-dotnet.
    fun run(): Report {
        val module = args.option("module")
        val provider = args.option("provider")
        // Whatever was given is not repeated in a message: it may be a connection string.
        val variable = args.option("connection") ?: DEFAULT_VARIABLE
        val problem =
            when {
                args.positional.size > 2 -> {
                    "eolent db import takes only options"
                }

                (args.options.keys + args.flags).any { it !in ALLOWED } -> {
                    "eolent db import takes only ${ALLOWED.joinToString(", ")}"
                }

                module == null || !PASCAL.matches(module) -> {
                    "give --module, starting with a capital letter (letters and digits only)"
                }

                provider != null && DbKind.entries.none { it.provider == provider } -> {
                    "--provider is postgresql or mysql"
                }

                !VARIABLE.matches(variable) -> {
                    "--connection is the name of an environment variable that holds the connection string, never the " +
                        "connection string itself (it would stay in the shell history)"
                }

                else -> {
                    null
                }
            }
        if (problem !=
            null
        ) {
            return Report("usage", ok = false, dryRun = args.dryRun, steps = emptyList(), error = "$problem; see `eolent help`")
        }

        var url = environment.variable(variable)
        return try {
            if (url.isNullOrEmpty()) url = environment.readSecret("$variable (the connection string)")
            if (url.isNullOrEmpty()) throw ImportException("set the environment variable $variable to the connection string")
            val report = import(module!!, variable, url, provider)
            val next =
                if (args.flag("for-load") && !args.dryRun) {
                    "answer what is open in import/$module.import.md (edit import/$module.import.json), then `eolent load add`"
                } else {
                    nextStep(args.dryRun, module, report)
                }
            Report(COMMAND, ok = true, dryRun = args.dryRun, steps = steps, error = null, next = listOf(next))
        } catch (exception: ImportException) {
            failed(DbConnections.scrub(exception.message.orEmpty(), url))
        } catch (exception: SQLException) {
            // The message of a driver about a connection string can quote a part of it.
            failed("the database could not be read: " + DbConnections.scrub(exception.message.orEmpty(), url))
        } catch (exception: IOException) {
            failed("a file could not be read or written: " + DbConnections.scrub(exception.toString(), url))
        } catch (_: IllegalArgumentException) {
            failed(notUnderstood(variable, provider))
        } catch (exception: ReflectiveOperationException) {
            failed("the MySQL driver could not be loaded (${exception.javaClass.simpleName})")
        }
    }

    private fun failed(error: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = steps, error = error)

    private fun notUnderstood(
        variable: String,
        provider: String?,
    ): String {
        val which = provider ?: "postgresql or mysql"
        return "the connection string in $variable is not one the $which driver understands " +
            "(a JDBC URL: jdbc:postgresql://host:port/database?user=...&password=... or jdbc:mysql://...)"
    }

    @Suppress("ThrowsCount") // The checks of the command in the order of eolent-dotnet.
    private fun import(
        module: String,
        variable: String,
        url: String,
        provider: String?,
    ): ImportReport {
        val kind = DbConnections.kindOf(url) ?: throw ImportException(notUnderstood(variable, provider))
        if (provider != null && provider != kind.provider) {
            throw ImportException("--provider is $provider, but the connection string in $variable is for ${kind.provider}")
        }
        val folder = workingDirectory.resolve("import")
        val file = folder.resolve("$module.import.json")
        val previous = if (file.exists()) ReportJson.read(file.readText(), file.toString()) else null
        val description = args.option("describe")?.let { readDescription(workingDirectory.resolve(it).normalize()) }
        val chosen =
            args
                .option("tables")
                ?.split(',')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
        val driver = args.option("driver")?.let { workingDirectory.resolve(it).normalize() }
        val named = args.option("schema") ?: previous?.schema

        // The merge changes the earlier report it is given, so each plan reads it anew.
        val before = previous?.let { ReportJson.write(it) }
        var loaded: String? = null
        var schema: DbSchema? = null
        val report =
            DbConnections.open(kind, url, workingDirectory, driver, { loaded = it }) { connection ->
                val reader = readerFor(kind, connection, named)
                val read = reader.read()
                read.driver = loaded
                schema = read
                planCounted(reader, read) {
                    PlanInput(
                        module,
                        read,
                        chosen,
                        before?.let { ReportJson.read(it, file.toString()) },
                        description,
                        earlier(folder, module, read),
                        modules(folder),
                    )
                }
            } ?: throw ImportException(notUnderstood(variable, provider))

        val found = schema!!
        ReferenceEnforcement.mark(report, found)
        write(file, ReportJson.write(report))
        val forLoad = args.flag("for-load")
        write(folder.resolve("$module.import.md"), ImportMarkdown.render(report, forLoad))
        // A load writes into the application's own tables: nothing is adopted, so there is no script.
        if (!forLoad) writeScripts(folder, module, kind, AdoptionScripts.generate(report, found))
        return report
    }

    private fun writeScripts(
        folder: Path,
        module: String,
        kind: DbKind,
        scripts: ScriptSet,
    ) {
        write(folder.resolve("$module.adopt.${kind.provider}.sql"), scripts.adopt)
        val rollback = folder.resolve("$module.rollback.${kind.provider}.sql")
        val empties =
            AdoptionScripts.parse(scripts.rollback).isEmpty() &&
                rollback.exists() &&
                AdoptionScripts.parse(rollback.readText()).isNotEmpty()
        if (empties) {
            val target = workingDirectory.relativize(rollback).toString().replace('\\', '/')
            val why = "kept: it removes what an earlier adoption added, and the new one would remove nothing"
            steps += ReportStep("replace", target, "skipped", why)
        } else {
            write(rollback, scripts.rollback)
        }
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

    // A first plan says which columns are asked about or declared; their rows without a target are then counted.
    private fun planCounted(
        reader: SchemaReader,
        schema: DbSchema,
        input: () -> PlanInput,
    ): ImportReport {
        reader.countMissingTargets(schema, DeclaredReferences.toCount(ImportPlanner.plan(input())))
        return ImportPlanner.plan(input())
    }

    private fun readDescription(path: Path): ImportDescription {
        if (!Files.isRegularFile(path)) throw ImportException("there is no file $path")
        return ReportJson.readDescription(path.readText(), path.toString())
    }

    /**
     * The tables that the reports of other modules import from the same database, by their name in this schema
     * (`schema.table` for another schema).
     */
    private fun earlier(
        folder: Path,
        module: String,
        schema: DbSchema,
    ): Map<String, EarlierTable> {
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

    // The report is what the command is for and is made anew from the database and the answers, so it is written over.
    private fun write(
        path: Path,
        text: String,
    ) {
        val target = workingDirectory.relativize(path).toString().replace('\\', '/')
        val existing = if (path.exists()) path.readText() else null
        if (existing == text) {
            steps += ReportStep("edit", target, "skipped", "already the same")
            return
        }
        val detail = if (existing == null) "new" else "written over"
        if (!args.dryRun) {
            Files.createDirectories(path.parent)
            Files.writeString(path, text)
        }
        steps += ReportStep("edit", target, if (args.dryRun) "planned" else "done", detail)
    }

    private companion object {
        const val COMMAND = "db import"
        const val DEFAULT_VARIABLE = "EOLENT_DB_CONNECTION"
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val VARIABLE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        val ALLOWED =
            setOf(
                "--module",
                "--provider",
                "--schema",
                "--connection",
                "--tables",
                "--describe",
                "--driver",
                "--for-load",
                "--json",
                "--dry-run",
            )
    }
}

// What the report says to do next.
private fun nextStep(
    dryRun: Boolean,
    module: String,
    report: ImportReport,
): String =
    when {
        dryRun -> {
            "run the command without --dry-run to write these files"
        }

        ImportModel.open(report).isNotEmpty() -> {
            "answer what is open in import/$module.import.md (edit import/$module.import.json), then run the command again"
        }

        else -> {
            "`eolent db import --module $module --generate` writes the module; what is left to answer in " +
                "import/$module.import.md is needed only to switch writing on, to name codes or to show a key as a number"
        }
    }

// The modules that have a report.
private fun modules(folder: Path): Set<String> {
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
