package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent module add <Name> --entity <Entity> [--plural <Plural>]`: writes a module into the application in the
 * current folder: the five layers of hub ADR 0004 as Gradle projects under `modules/<name>/`, its first entity with
 * create, get, list and change (a `name` field), its manifest, the migration for both of the application's database's
 * folders, and a test; then wires it into `settings.gradle.kts` and the host's `build.gradle.kts` below the lines
 * `eolent new` wrote for that. Never overwrites a file; a repeat skips what is already there.
 */
internal class ModuleAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        val name = args.positional.getOrNull(2)
        val entity = args.option("entity")
        problem(name, entity)?.let { return failed(it) }
        val app = application() ?: return failed(NOT_AN_APPLICATION)
        val values = values(name!!, entity!!, app)
        val engine = TemplateEngine(values)
        val files =
            Templates.index(TEMPLATE).map { path ->
                engine.render(path).removeSuffix(".tmpl") to
                    engine.render(String(Templates.resource("${Templates.ROOT}/$TEMPLATE/$path"), Charsets.UTF_8)).toByteArray()
            }
        val steps = files.map { (path, content) -> step(path, content) }
        val conflicts = steps.count { it.status == FAILED }
        if (conflicts > 0) {
            val error = "$conflicts file(s) already exist with other content; nothing was written"
            return Report(COMMAND, ok = false, dryRun = args.dryRun, steps = steps.map(::notWritten), error = error)
        }
        val module = values.getValue("module")
        val includes = LAYERS.map { layer -> "include(\":modules:$module:$module${if (layer.isEmpty()) "" else "-$layer"}\")" }
        val dependency = "    implementation(project(\":modules:$module:$module\"))"
        val edits =
            listOf(
                anchoredEdit("settings.gradle.kts", SETTINGS_ANCHOR, includes),
                anchoredEdit("build.gradle.kts", BUILD_ANCHOR, listOf(dependency)),
            )
        edits
            .firstOrNull {
                it.status == FAILED
            }?.let { return Report(COMMAND, ok = false, dryRun = args.dryRun, steps = steps + edits, error = it.detail) }
        if (!args.dryRun) {
            files.zip(steps).filter { (_, step) -> step.status == "done" }.forEach { (file, _) ->
                val path = workingDirectory.resolve(file.first)
                Files.createDirectories(path.parent)
                Files.write(path, file.second)
            }
            write("settings.gradle.kts", SETTINGS_ANCHOR, includes)
            write("build.gradle.kts", BUILD_ANCHOR, listOf(dependency))
        }
        val plural = values.getValue("Plural")
        val next =
            listOf(
                "./gradlew build    (the module's test runs on a real database)",
                "grant ${values.getValue("Module")}.$plural.Read, .Create and .Update to the roles that need them",
            )
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = steps + edits, error = null, next = next)
    }

    private fun problem(
        name: String?,
        entity: String?,
    ): String? {
        val plural = args.option("plural")
        return when {
            name == null -> "give the module's name: eolent module add <Name> --entity <Entity>"
            !name.matches(PASCAL) -> "the module name '$name' must be PascalCase (letters and digits, a capital first)"
            entity == null -> "give the module's first entity: --entity <Entity>"
            !entity.matches(PASCAL) -> "the entity '$entity' must be PascalCase"
            plural != null && !plural.matches(PASCAL) -> "the plural '$plural' must be PascalCase"
            args.positional.size > WORDS -> "unexpected '${args.positional[WORDS]}'"
            else -> null
        }
    }

    private data class Application(
        val name: String,
        val pkg: String,
        val database: String,
    )

    // The application in the current folder, from the eolent.json that `eolent new` wrote.
    private fun application(): Application? {
        val marker = workingDirectory.resolve("eolent.json")
        if (!Files.isRegularFile(marker)) return null
        val json = runCatching { JsonMapper.builder().build().readTree(Files.readString(marker)) }.getOrNull() ?: return null
        if (json["stack"]?.asString() != "kotlin") return null
        val name = json["name"]?.asString() ?: return null
        val pkg = json["package"]?.asString() ?: return null
        return Application(name, pkg, json["database"]?.asString() ?: "postgresql")
    }

    private fun values(
        name: String,
        entity: String,
        app: Application,
    ): Map<String, String> {
        val plural = args.option("plural") ?: "${entity}s"
        val kebab = words(name).joinToString("-")
        val pkg = "${app.pkg}.${words(name).joinToString("")}"
        val table = (words(name) + words(entity)).joinToString("_")
        return mapOf(
            "Module" to name,
            "module" to kebab,
            "moduleName" to kebab,
            "Package" to pkg,
            "PackagePath" to pkg.replace('.', '/'),
            "AppName" to app.name,
            "AppPackage" to app.pkg,
            "AppPackagePath" to app.pkg.replace('.', '/'),
            "Entity" to entity,
            "entity" to entity.replaceFirstChar { it.lowercase(Locale.ROOT) },
            "entityWords" to words(entity).joinToString(" "),
            "Plural" to plural,
            "plural" to plural.replaceFirstChar { it.lowercase(Locale.ROOT) },
            "pluralWords" to words(plural).joinToString(" "),
            "PLURAL" to words(plural).joinToString("_").uppercase(Locale.ROOT),
            "path" to words(plural).joinToString("-"),
            "operationPrefix" to camel(kebab) + plural,
            "table" to table,
            "MigrationVersion" to migrationVersion(table).toString(),
        )
    }

    /** The version of this table's migration when it exists (a repeat), else one more than the highest of either folder. */
    private fun migrationVersion(table: String): Int {
        val versions =
            listOf("postgresql", "mysql").flatMap { vendor ->
                val folder = workingDirectory.resolve("src/main/resources/db/migration/$vendor")
                if (!Files.isDirectory(folder)) {
                    emptyList()
                } else {
                    Files.list(folder).use { files -> files.map { it.fileName.toString() }.toList() }
                }
            }
        versions.firstNotNullOfOrNull { MIGRATION.matchEntire(it)?.takeIf { m -> m.groupValues[2] == table } }?.let {
            return it.groupValues[1].toInt()
        }
        return (
            versions
                .mapNotNull {
                    MIGRATION
                        .matchEntire(it)
                        ?.groupValues
                        ?.get(1)
                        ?.toInt()
                }.maxOrNull() ?: 0
        ) + 1
    }

    private fun step(
        path: String,
        content: ByteArray,
    ): ReportStep {
        val file = workingDirectory.resolve(path)
        return when {
            !Files.exists(file) -> ReportStep("edit", path, if (args.dryRun) "planned" else "done")
            Files.readAllBytes(file).contentEquals(content) -> ReportStep("edit", path, "skipped", "already the same")
            else -> ReportStep("edit", path, FAILED, "exists with other content; not overwritten")
        }
    }

    // A file `eolent new` wrote, with an anchor line below which the module's lines go.
    private fun anchoredEdit(
        file: String,
        anchor: String,
        lines: List<String>,
    ): ReportStep {
        val path = workingDirectory.resolve(file)
        val text = if (Files.isRegularFile(path)) Files.readString(path) else return ReportStep("edit", file, FAILED, "$file is missing")
        return when {
            lines.all { it in text.lines() } -> {
                ReportStep("edit", file, "skipped", "already wired")
            }

            text.lines().none { it.trim() == anchor } -> {
                ReportStep("edit", file, FAILED, "$file has no line '$anchor': add these lines by hand: ${lines.joinToString("; ")}")
            }

            else -> {
                ReportStep("edit", file, if (args.dryRun) "planned" else "done", "lines below '$anchor'")
            }
        }
    }

    private fun write(
        file: String,
        anchor: String,
        lines: List<String>,
    ) {
        val path = workingDirectory.resolve(file)
        val text = Files.readString(path)
        val missing = lines.filter { it !in text.lines() }
        if (missing.isEmpty()) return
        val result =
            text.lines().flatMap { line -> if (line.trim() == anchor) listOf(line) + missing else listOf(line) }.joinToString("\n")
        Files.writeString(path, result)
    }

    private fun notWritten(step: ReportStep): ReportStep =
        if (step.status == "done") step.copy(status = "planned", detail = "not written: a conflict stopped the command") else step

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "module add"
        const val FAILED = "failed"
        const val TEMPLATE = "module"

        /** `module`, `add`, the name. */
        const val WORDS = 3
        const val SETTINGS_ANCHOR = "// The modules of this application (eolent module add writes their includes below this line)."
        const val BUILD_ANCHOR = "// The modules of this application (eolent module add writes one line per module below this one)."
        const val NOT_AN_APPLICATION =
            "the current folder is not a Kotlin application made with eolent new (no eolent.json with stack kotlin, name and package)"
        val LAYERS = listOf("domain", "contracts", "application", "infrastructure", "api", "")
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val MIGRATION = Regex("^V(\\d+)__(.+)\\.sql$")

        fun words(pascal: String): List<String> =
            Regex("[A-Z][a-z0-9]*|[a-z0-9]+").findAll(pascal).map { it.value.lowercase(Locale.ROOT) }.toList()

        fun camel(kebab: String): String =
            kebab.split('-').mapIndexed { i, w -> if (i == 0) w else w.replaceFirstChar { it.uppercase(Locale.ROOT) } }.joinToString("")
    }
}

/** The templates packed into this jar, with the index of each (a jar's resources cannot be listed). */
internal object Templates {
    const val ROOT = "META-INF/eolent/templates"

    fun resource(path: String): ByteArray =
        Templates::class.java.classLoader
            .getResourceAsStream(path)
            ?.use { it.readAllBytes() } ?: error("$path is not in the jar")

    fun index(template: String): List<String> =
        String(resource("$ROOT/$template/index.txt"), Charsets.UTF_8).lines().filter { it.isNotBlank() }
}
