package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.Args
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.SQLException
import kotlin.io.path.exists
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
    private var stops = 0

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
            val next = afterImport(module, report)
            val error =
                if (stops == 0) {
                    null
                } else {
                    val written = if (args.dryRun) "nothing is written (--dry-run)" else "the report and the scripts are written"
                    "$stops change(s) of the database stop the generated code (import/$module.changes.md); $written. " +
                        "`eolent db import --module $module --generate` changes the files that nobody changed"
                }
            Report(COMMAND, ok = error == null, dryRun = args.dryRun, steps = steps, error = error, next = listOf(next))
        } catch (exception: ImportException) {
            failed(DbConnections.scrub(exception.message.orEmpty(), url, keepDatabase = true))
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

    private fun afterImport(
        module: String,
        report: ImportReport,
    ): String =
        if (args.flag("for-load") && !args.dryRun) {
            "answer what is open in import/$module.import.md (edit import/$module.import.json), then `eolent load add`"
        } else {
            nextStep(args.dryRun, module, report)
        }

    // What changed: against the report the code was generated from when there is one, so that a stop is not forgotten by
    // the next import; else against the earlier report. The number of stops.
    private fun changes(
        module: String,
        earlier: String?,
        report: ImportReport,
    ): Int {
        val recordFile = workingDirectory.resolve(GeneratedRecord.path(module))
        val record = if (recordFile.exists()) GeneratedRecord.parse(recordFile.readText(), recordFile.toString()) else null
        val baseline = record?.report() ?: earlier?.let { ReportJson.read(it, "the earlier report") } ?: return 0
        val changes = SchemaChanges.compare(baseline, report, generated = record != null)
        changes.sortedByDescending { it.stop }.forEach {
            steps += ReportStep("change", it.what, if (it.stop) "stop" else "information", it.means)
        }
        val file = workingDirectory.resolve("import/$module.changes.md")
        if (changes.isNotEmpty() || file.exists()) {
            val since = if (record == null) "the import before" else "the import that the module was generated from"
            val lines = if (changes.isEmpty()) "Nothing.\n" else SchemaChanges.lines(changes)
            write(file, "# What changed in the database of the module $module\n\nSince $since.\n\n$lines")
        }
        return changes.count { it.stop }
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
        val (found, report) =
            DbConnections.open(kind, url, workingDirectory, driver, { loaded = it }) { connection ->
                ReadPlan(folder, module).read(connection, kind, named, loaded, chosen, description) {
                    before?.let { ReportJson.read(it, file.toString()) }
                }
            } ?: throw ImportException(notUnderstood(variable, provider))

        ReferenceEnforcement.mark(report, found)
        val forLoad = args.flag("for-load")
        // What stops the generated code is not asked of a load, which generates none over these tables.
        if (!forLoad) stops = changes(module, previous?.let { before }, report)
        write(file, ReportJson.write(report))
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

    private fun readDescription(path: Path): ImportDescription {
        if (!Files.isRegularFile(path)) throw ImportException("there is no file $path")
        return ReportJson.readDescription(path.readText(), path.toString())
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
