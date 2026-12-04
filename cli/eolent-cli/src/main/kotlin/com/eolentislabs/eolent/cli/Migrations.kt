package com.eolentislabs.eolent.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * The application's own Flyway migrations: one folder per database (`src/main/resources/db/migration/<vendor>`), the same
 * versions in both, so the application can move to the other database. `entity add` writes an entity's table there and
 * `migrations add` an empty pair for a change written by hand.
 */
internal object Migrations {
    val VENDORS = listOf("postgresql", "mysql")
    private val FILE = Regex("^V(\\d+)__(.+)\\.sql$")

    fun folder(vendor: String): String = "src/main/resources/db/migration/$vendor"

    /** Every migration of either folder: its version, name and vendor. */
    fun all(root: Path): List<Triple<Int, String, String>> =
        VENDORS.flatMap { vendor ->
            val folder = root.resolve(folder(vendor))
            if (!Files.isDirectory(folder)) return@flatMap emptyList()
            Files.list(folder).use { files ->
                files
                    .map { it.fileName.toString() }
                    .toList()
                    .mapNotNull { FILE.matchEntire(it) }
                    .map { Triple(it.groupValues[1].toInt(), it.groupValues[2], vendor) }
            }
        }

    /** The version of the migration named [name] when either folder has it (a repeat), else one more than the highest. */
    fun version(
        root: Path,
        name: String,
    ): Int {
        val all = all(root)
        return all.firstOrNull { it.second == name }?.first ?: ((all.maxOfOrNull { it.first } ?: 0) + 1)
    }

    fun fileName(
        version: Int,
        name: String,
    ): String = "V${version}__$name.sql"
}

/**
 * `eolent migrations add <Name>`: an empty migration with the next free version in both databases' folders, for a change
 * written by hand (`entity add` writes an entity's table itself). A repeat finds the pair by its name and leaves a file
 * that exists alone, edited or not; only a missing one is written. `eolent migrations apply`: the application's
 * `eolentMigrate` task, which applies the migrations to the development database (or DB_URL) and exits before the host
 * serves anything.
 */
internal class MigrationsCommand(
    private val args: Args,
    private val workingDirectory: Path,
    private val runner: ToolRunner,
) {
    private val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")

    fun run(): Report {
        val sub = args.positional.getOrNull(1)
        val command = "migrations ${sub.orEmpty()}".trim()
        val problem = usageProblem(sub)
        if (problem != null) {
            return Report("usage", ok = false, dryRun = args.dryRun, steps = emptyList(), error = "$problem; see `eolent help`")
        }
        val app = Application.at(workingDirectory) ?: return failed(command, Application.NOT_AN_APPLICATION)
        return if (sub == "add") add(app, args.positional[2]) else apply(app)
    }

    private fun usageProblem(sub: String?): String? =
        when {
            sub != "add" && sub != "apply" -> "give the migrations command: eolent migrations add <Name>, or eolent migrations apply"
            sub == "add" && args.positional.size < ADD_WORDS -> "give the migration's name: eolent migrations add <Name>"
            sub == "add" && !PASCAL.matches(args.positional[2]) -> "the migration's name is PascalCase, like AddTicketNote"
            args.positional.size > (if (sub == "add") ADD_WORDS else APPLY_WORDS) -> "unexpected '${args.positional.last()}'"
            else -> null
        }

    private fun add(
        app: Application,
        pascal: String,
    ): Report {
        val name = EntityNames.words(pascal).joinToString("_")
        val halves = Migrations.all(app.root).filter { it.second == name }
        if (halves.map { it.first }.distinct().size > 1) {
            val where = halves.joinToString(" and ") { "V${it.first} in ${Migrations.folder(it.third)}" }
            return failed("migrations add", "$pascal has two versions ($where): give both halves the same one; nothing was written")
        }
        val version = Migrations.version(app.root, name)
        val taken = Migrations.all(app.root).filter { it.first == version && it.second != name }
        val steps =
            Migrations.VENDORS.map { vendor ->
                val path = "${Migrations.folder(vendor)}/${Migrations.fileName(version, name)}"
                when {
                    Files.exists(app.root.resolve(path)) -> {
                        ReportStep("edit", path, "skipped", "exists; left as it is")
                    }

                    taken.any { it.third == vendor } -> {
                        ReportStep("edit", path, FAILED, "version $version is another migration in ${Migrations.folder(vendor)}")
                    }

                    else -> {
                        ReportStep("edit", path, if (args.dryRun) "planned" else "done")
                    }
                }
            }
        steps.firstOrNull { it.status == FAILED }?.let { conflict ->
            val notWritten = steps.map { if (it.status == "done") it.copy(status = "planned", detail = "not written") else it }
            return Report(
                "migrations add",
                ok = false,
                dryRun = args.dryRun,
                steps = notWritten,
                error = "${conflict.detail}; nothing was written",
            )
        }
        if (!args.dryRun) {
            steps.filter { it.status == "done" }.forEach { step ->
                val file = app.root.resolve(step.target)
                Files.createDirectories(file.parent)
                Files.writeString(file, header(pascal, file.parent.fileName.toString()))
            }
        }
        val next =
            listOf(
                "write the change in both files (the same version on PostgreSQL and MySQL), look at them and commit them",
                "eolent migrations apply    (the development database: docker compose up -d first)",
            )
        return Report("migrations add", ok = true, dryRun = args.dryRun, steps = steps, error = null, next = next)
    }

    private fun header(
        pascal: String,
        vendor: String,
    ): String {
        val title = if (vendor == "mysql") "MySQL" else "PostgreSQL"
        return """
            -- $pascal, on $title. Write the change below. Flyway applies each migration once, in version order: change a
            -- migration only before it is applied anywhere; after that, add a new one. The other database's folder has the
            -- same version, which makes the same change.

            """.trimIndent()
    }

    private fun apply(app: Application): Report {
        val step = "${gradlew()} $TASK"
        if (args.dryRun) {
            return Report("migrations apply", ok = true, dryRun = true, steps = listOf(ReportStep("run", step, "planned")), error = null)
        }
        val build = app.root.resolve("build.gradle.kts")
        if (!Files.isRegularFile(build) || !Files.readString(build).contains("\"$TASK\"")) {
            return failed(
                "migrations apply",
                "the build has no $TASK task (an application made before it existed): copy it from a new application's build.gradle.kts",
            )
        }
        // As in web sync: a generated application asks for the Eolent artifacts of EOLENT_REPOSITORY first when it is set.
        val repository =
            System
                .getenv("EOLENT_REPOSITORY")
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf("-Peolent.repository=$it") }
                .orEmpty()
        val result = runner.run(listOf(app.root.resolve(gradlew()).toString(), TASK, "-q") + repository, app.root)
        val ok = result.exitCode == 0
        val detail = if (ok) "the database is migrated" else failure(result.stdout + "\n" + result.stderr)
        return Report(
            "migrations apply",
            ok = ok,
            dryRun = false,
            steps = listOf(ReportStep("run", step, if (ok) "done" else FAILED, detail)),
            error = if (ok) null else "the migrations were not applied",
        )
    }

    private fun gradlew(): String = if (windows) "gradlew.bat" else "./gradlew"

    /**
     * What Flyway says about a failed migration (the version, the database's message, the file), found in the host's
     * log among the stack traces; the end of the output when Flyway said nothing (no database, a build error).
     */
    private fun failure(output: String): String {
        val lines = output.lines()
        val found =
            listOfNotNull(
                lines.firstOrNull { FLYWAY_FAILED.containsMatchIn(it) }?.substringAfter(" : ")?.trim(),
                lines.firstOrNull { it.startsWith("Message ") }?.substringAfter(":")?.trim(),
                lines
                    .firstOrNull { it.startsWith("Location ") }
                    ?.substringAfter(":")
                    ?.substringBefore(" (")
                    ?.trim(),
            )
        return if (found.isEmpty()) WebTool.tail(output) else found.joinToString("; ")
    }

    private fun failed(
        command: String,
        problem: String,
    ) = Report(command, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val FAILED = "failed"
        const val TASK = "eolentMigrate"

        /** `migrations`, `add`, the name. */
        const val ADD_WORDS = 3
        const val APPLY_WORDS = 2
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val FLYWAY_FAILED = Regex("Migration of .* failed")
    }
}
