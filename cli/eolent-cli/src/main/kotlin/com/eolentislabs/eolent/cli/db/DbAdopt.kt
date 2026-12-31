package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.Args
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import tools.jackson.core.JacksonException
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.SQLException
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * `eolent db adopt`: shows the adoption or rollback script of a module and, with `--apply` and the name of the database
 * typed, runs it. It runs only statements that it can make again from the database as it is now and the report, so a
 * script that was edited, or a database that changed since the import, is refused.
 */
@Suppress("TooManyFunctions") // One command: its checks, what it shows and how it runs.
internal class DbAdopt(
    private val args: Args,
    private val workingDirectory: Path,
    private val environment: HostingEnvironment,
) {
    private val steps = mutableListOf<ReportStep>()
    private val next = mutableListOf<String>()
    private val rollback get() = args.flag("rollback")

    @Suppress("CyclomaticComplexMethod") // The checks of the command in their order.
    fun run(): Report {
        val module = args.option("module")
        val variable = args.option("connection") ?: DEFAULT_VARIABLE
        val problem =
            when {
                args.positional.size > 2 -> {
                    "eolent db adopt takes only options"
                }

                (args.options.keys + args.flags).any { it !in ALLOWED } -> {
                    "eolent db adopt takes only ${ALLOWED.joinToString(", ")}"
                }

                module == null || !PASCAL.matches(module) -> {
                    "give --module, starting with a capital letter (letters and digits only)"
                }

                !VARIABLE.matches(variable) -> {
                    "--connection is the name of an environment variable that holds the connection string, never the " +
                        "connection string itself (it would stay in the shell history)"
                }

                else -> {
                    null
                }
            }
        if (problem != null) {
            return Report("usage", ok = false, dryRun = args.dryRun, steps = emptyList(), error = "$problem; see `eolent help`")
        }

        var url = environment.variable(variable)
        return try {
            val report = readReport(module!!)
            // What can be told without the database is told first: the connection string is asked for only when there is
            // something to run.
            val script = readScript(module, report) ?: return done(null)
            if (url.isNullOrEmpty()) url = environment.readSecret("$variable (the connection string)")
            if (url.isNullOrEmpty()) throw ImportException("set the environment variable $variable to the connection string")
            adopt(module, report, script, variable, url)
            done(null)
        } catch (refusal: Refusal) {
            done(refusal.message)
        } catch (exception: ImportException) {
            done(DbConnections.scrub(exception.message.orEmpty(), url, keepDatabase = true))
        } catch (exception: SQLException) {
            done("the database could not be reached: " + DbConnections.scrub(exception.message.orEmpty(), url))
        } catch (exception: IOException) {
            done("a file could not be read or written: " + DbConnections.scrub(exception.toString(), url))
        } catch (_: IllegalArgumentException) {
            done("the connection string in $variable is not one the driver understands (a JDBC URL)")
        } catch (exception: ReflectiveOperationException) {
            done("the MySQL driver could not be loaded (${exception.javaClass.simpleName})")
        }
    }

    private fun done(error: String?) =
        Report(COMMAND, ok = error == null, dryRun = args.dryRun, steps = steps, error = error, next = next.ifEmpty { null })

    private fun readReport(module: String): ImportReport {
        val file = workingDirectory.resolve("import/$module.import.json")
        if (!file.exists()) throw ImportException("there is no import/$module.import.json: run eolent db import --module $module first")
        val report = ReportJson.read(file.readText(), "import/$module.import.json")
        val open = report.compatibility.filter { it.answer != "safe" }
        if (!rollback && open.isNotEmpty()) {
            throw ImportException(
                "the other application is not known to stand what the script adds (compatibility in import/$module.import.json):\n" +
                    open.joinToString("\n") { "  ${it.id} [${it.answer ?: "no answer"}] ${it.question}" },
            )
        }
        return report
    }

    private class Target(
        val schema: DbSchema,
        val steps: List<ScriptStep>,
    )

    private class Script(
        val kind: DbKind,
        val name: String,
        val written: List<ScriptStep>,
    )

    // The script of the report's database; null when it has no statement. The MySQL driver is looked for here too.
    @Suppress("ThrowsCount") // The checks of the command in their order.
    private fun readScript(
        module: String,
        report: ImportReport,
    ): Script? {
        val kind =
            DbKind.entries.firstOrNull { it.provider == report.database }
                ?: throw ImportException("import/$module.import.json is of a ${report.database} database, which eolent does not adopt")
        val name = "$module.${if (rollback) "rollback" else "adopt"}.${kind.provider}.sql"
        val file = workingDirectory.resolve("import/$name")
        if (!file.exists()) throw ImportException("there is no import/$name: run eolent db import --module $module again")
        val written = AdoptionScripts.parse(file.readText())
        if (written.isEmpty()) {
            steps += ReportStep("run", "import/$name", "skipped", "it has no statement: there is nothing to do")
            return null
        }
        if (kind == DbKind.MYSQL && args.option("driver") == null) DbConnections.find(workingDirectory)
        return Script(kind, name, written)
    }

    private fun adopt(
        module: String,
        report: ImportReport,
        script: Script,
        variable: String,
        url: String,
    ) {
        val kind = script.kind
        val name = script.name
        val written = script.written
        if (DbConnections.kindOf(url) != kind) {
            throw ImportException("the connection string in $variable is not a ${report.database} JDBC URL")
        }
        val database = Database(kind, url, args.option("driver")?.let { workingDirectory.resolve(it).normalize() }, variable)
        val target = database.use { match(it, kind, module, written, name) }
        // On MySQL a schema is a database, and it is the one the statements name.
        val current = if (kind == DbKind.POSTGRESQL) database.use { single(it, "SELECT current_database()") } else report.schema
        val place = show(module, report, url, name, target, current) ?: return
        apply(database, module, name, written, place)
    }

    // A connection of its own for each thing: the reader leaves its session read-only, which the statements are not.
    private inner class Database(
        val kind: DbKind,
        val url: String,
        val driver: Path?,
        val variable: String,
    ) {
        fun <T> use(work: (Connection) -> T): T {
            // What the work returns may be null, which the opening takes for a URL the driver does not understand.
            val done =
                DbConnections.open(kind, url, workingDirectory, driver) { listOf(work(it)) }
                    ?: throw ImportException("the connection string in $variable is not one the ${kind.provider} driver understands")
            return done.single()
        }
    }

    // A refusal in the command's own words, made of names that it shows anyway: nothing of the connection to take out,
    // and a database that is named like the module would take the module's name with it.
    private class Refusal(
        message: String,
    ) : RuntimeException(message)

    // What the script is made of now, from the database and the report: the file has to say the same.
    private fun match(
        connection: Connection,
        kind: DbKind,
        module: String,
        written: List<ScriptStep>,
        name: String,
    ): Target {
        val text = workingDirectory.resolve("import/$module.import.json").readText()
        val report = ReportJson.read(text, "import/$module.import.json")
        val reading = ReadPlan(workingDirectory.resolve("import"), module)
        // Only the tables that the module imports: another table that the schema got since is not a reason to refuse,
        // and least of all the rollback.
        val taken = report.tables.filter { it.decision == ImportReport.IMPORT }.map { it.table }
        val (schema, now) =
            reading.read(connection, kind, report.schema, only = taken) {
                ReportJson.read(text, "import/$module.import.json")
            }
        val changes = SchemaChanges.compare(report, now, generated = false, importedOnly = true)
        if (changes.isNotEmpty()) {
            throw Refusal(
                "the database changed since the import, so nothing is run; run eolent db import --module $module again:\n" +
                    SchemaChanges.lines(changes).trimEnd(),
            )
        }
        val scripts = AdoptionScripts.generate(now, schema)
        val made = AdoptionScripts.parse(if (rollback) scripts.rollback else scripts.adopt)
        if (made.map { it.sql } != written.map { it.sql }) {
            throw Refusal(
                "import/$name is not the script that the database and the report make now (one of them changed, or the file " +
                    "was edited), so nothing is run; run eolent db import --module $module again",
            )
        }
        return Target(schema, made)
    }

    private class Place(
        val server: String,
        val database: String,
        val target: Target,
        val together: Boolean,
    )

    // Shows what would run and where; null when nothing is to be run.
    @Suppress("LongParameterList") // What is shown.
    private fun show(
        module: String,
        report: ImportReport,
        url: String,
        name: String,
        target: Target,
        database: String,
    ): Place? {
        // The host and port of the URL, never its credentials.
        val server =
            url
                .substringAfter("//")
                .substringBefore('/')
                .substringBefore('?')
                .substringAfterLast('@')
        val postgres = target.schema.kind == DbKind.POSTGRESQL
        // One transaction where the engine can: not for the adoption on PostgreSQL, whose fill commits as it goes and whose
        // index is built while writes go on, and never on MySQL, which has no transaction around a change of a table.
        val together = rollback && postgres
        val prompt = environment.prompt
        val how =
            if (together) {
                "In one transaction: all of it or nothing."
            } else {
                "Statement by statement, each on its own; it can be run again after a stop."
            }
        prompt.println("import/$name\nServer: $server (${report.database} ${target.schema.serverVersion})\nDatabase: $database\n$how\n")
        target.steps.forEachIndexed { index, step -> prompt.println("-- step ${index + 1}: ${step.title}\n${step.sql}\n") }
        prompt.flush()
        if (!args.flag("apply") || args.dryRun) {
            target.steps.forEach { steps += ReportStep("run", it.title, "planned") }
            val option = if (rollback) " --rollback" else ""
            next += "nothing was run; `eolent db adopt --module $module$option --apply` runs these statements on the database " +
                "$database on $server"
            return null
        }
        val typed =
            args.option("database")
                ?: environment.ask("Type the name of the database to run these ${target.steps.size} steps on $server: ")
                ?: throw Refusal(
                    "there is no terminal to ask at: give --database <name of the database> to run the statements on $database on $server",
                )
        if (typed.trim() != database) {
            throw Refusal("the name that was given is not the name of the database ($database): nothing was run")
        }
        return Place(server, database, target, together)
    }

    private fun single(
        connection: Connection,
        sql: String,
    ): String =
        connection.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                rows.next()
                rows.getString(1)
            }
        }

    private fun apply(
        database: Database,
        module: String,
        name: String,
        written: List<ScriptStep>,
        place: Place,
    ) {
        // A person may have read for a long while: the database is looked at once more.
        val target = database.use { match(it, database.kind, module, written, name) }
        database.use { connection -> execute(connection, database, module, target, place) }
    }

    private fun execute(
        connection: Connection,
        database: Database,
        module: String,
        target: Target,
        place: Place,
    ) {
        var outcome = "failed"
        try {
            if (place.together) together(connection, target) else target.steps.forEach { run(connection, it, database.kind) }
            outcome = "applied"
        } catch (exception: SQLException) {
            val message = DbConnections.scrub(exception.message.orEmpty(), database.url)
            // The record is a file of the project: the database's message can quote values of rows, so only its code goes in.
            outcome = "failed" + exception.sqlState?.let { " (SQL state $it)" }.orEmpty()
            val left =
                if (place.together) {
                    "The transaction was rolled back: nothing of the script is applied."
                } else {
                    "The statements before it are applied; the script can be run again."
                }
            throw ImportException("$message\n$left")
        } finally {
            record(module, place, outcome)
        }
    }

    private fun run(
        connection: Connection,
        step: ScriptStep,
        kind: DbKind,
    ) {
        // On MySQL a step is a few statements, which share the session.
        val statements =
            if (kind == DbKind.MYSQL) step.sql.split(Regex(";(\n|$)")).filter { it.isNotBlank() } else listOf(step.sql)
        try {
            statements.forEach { sql ->
                connection.createStatement().use { statement ->
                    statement.execute(sql)
                    var warning = statement.warnings
                    while (warning != null) {
                        environment.prompt.println(warning.message)
                        warning = warning.nextWarning
                    }
                }
            }
        } catch (exception: SQLException) {
            steps += ReportStep("run", step.title, "failed")
            throw exception
        }
        steps += ReportStep("run", step.title, "done")
    }

    // All the tables are locked first, with a short wait, and the locks are given back and asked for again when one is
    // not got: the script then never holds one table while it waits for another.
    private fun together(
        connection: Connection,
        target: Target,
    ) {
        val tables =
            target.schema.tables
                .map { it.name }
                .filter { name -> target.steps.any { it.title.startsWith("$name:") } }
                .sorted()
        connection.autoCommit = false
        try {
            for (attempt in 1..ATTEMPTS) {
                val before = steps.size
                try {
                    locked(connection, target, tables)
                    target.steps.forEach { run(connection, it, DbKind.POSTGRESQL) }
                    connection.commit()
                    return
                } catch (exception: SQLException) {
                    connection.rollback()
                    val retry = attempt < ATTEMPTS && exception.sqlState in LOCK_NOT_GOT
                    if (!retry || steps.drop(before).any { it.status == "done" }) throw exception
                    while (steps.size > before) steps.removeLast()
                    Thread.sleep(PAUSE_MILLISECONDS)
                }
            }
        } finally {
            connection.autoCommit = true
        }
    }

    private fun locked(
        connection: Connection,
        target: Target,
        tables: List<String>,
    ) {
        connection.createStatement().use { statement ->
            statement.execute("SET LOCAL lock_timeout = $LOCK_MILLISECONDS")
            tables.forEach {
                statement.execute("LOCK TABLE ${quote(target.schema.schema)}.${quote(it)} IN ACCESS EXCLUSIVE MODE")
            }
        }
    }

    private fun quote(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    // What was run, when and where: a list in import/<Module>.applied.json.
    private fun record(
        module: String,
        place: Place,
        outcome: String,
    ) {
        val target = "import/$module.applied.json"
        val file = workingDirectory.resolve(target)
        val all =
            try {
                (if (file.exists()) mapper.readTree(file.readText()) else null) as? ArrayNode ?: mapper.createArrayNode()
            } catch (_: JacksonException) {
                steps += ReportStep("edit", target, "skipped", "it cannot be read, so it is left as it is; this run is not recorded in it")
                return
            }
        val entry = all.addObject()
        entry.put("script", if (rollback) "rollback" else "adopt")
        entry.put("at", environment.now().toString())
        entry.put("server", place.server)
        entry.put("database", place.database)
        entry.put("hash", GeneratedRecord.hash(place.target.steps.joinToString("\n") { it.sql }))
        entry.put("outcome", outcome)
        Files.writeString(file, mapper.writeValueAsString(all).replace("\r\n", "\n") + "\n")
        steps += ReportStep("edit", target, "done", "this run")
    }

    private companion object {
        const val COMMAND = "db adopt"
        const val DEFAULT_VARIABLE = "EOLENT_DB_CONNECTION"
        const val ATTEMPTS = 240
        const val LOCK_MILLISECONDS = 500
        const val PAUSE_MILLISECONDS = 1000L
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val VARIABLE = Regex("^[A-Za-z_][A-Za-z0-9_]*$")

        // lock_not_available and deadlock_detected.
        val LOCK_NOT_GOT = setOf("55P03", "40P01")
        val ALLOWED =
            setOf("--module", "--apply", "--rollback", "--connection", "--database", "--driver", "--json", "--dry-run")
        val mapper: JsonMapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()
    }
}
