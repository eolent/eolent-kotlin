package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames
import com.eolentislabs.eolent.cli.Application
import com.eolentislabs.eolent.cli.Args
import com.eolentislabs.eolent.cli.EntityDefinitions
import com.eolentislabs.eolent.cli.FilePlan
import com.eolentislabs.eolent.cli.Isolation
import com.eolentislabs.eolent.cli.ModuleAdd
import com.eolentislabs.eolent.cli.ModuleNames
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import com.eolentislabs.eolent.cli.TemplateEngine
import com.eolentislabs.eolent.cli.WebCommand
import com.eolentislabs.eolent.cli.WebTool
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readText

/**
 * `eolent db import --module <Name> --generate`: writes a module over existing tables from the report that the owner has
 * answered (hub ADR 0018). It connects to nothing. While the report has an open question it writes nothing. A second run
 * writes what is new and changed; a file that a person changed is never overwritten (see [Update]).
 */
@Suppress("TooManyFunctions") // One command: its checks, what it writes and what it says next.
internal class DbGenerate(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    private val plan = FilePlan(workingDirectory, args.dryRun)

    fun run(): Report {
        val module = args.option("module")
        val problem =
            when {
                args.positional.size > 2 -> {
                    "eolent db import takes only options"
                }

                (args.options.keys + args.flags).any { it !in ALLOWED } -> {
                    "--generate reads the report only: it takes ${ALLOWED.joinToString(", ")}"
                }

                module == null || !PASCAL.matches(module) -> {
                    "give --module, starting with a capital letter (letters and digits only)"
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
        return try {
            val app = Application.at(workingDirectory) ?: throw ImportException(Application.NOT_AN_APPLICATION)
            generate(app, module!!)
        } catch (exception: ImportException) {
            failed(exception.message.orEmpty())
        } catch (exception: IOException) {
            failed("a file could not be read or written: $exception")
        }
    }

    private fun failed(error: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = plan.steps, error = error)

    @Suppress("ThrowsCount", "CyclomaticComplexMethod", "LongMethod") // The checks and writes of the command in their order.
    private fun generate(
        app: Application,
        name: String,
    ): Report {
        val report = read(name) ?: throw ImportException("there is no import/$name.import.json: run eolent db import --module $name first")
        val open = ImportModel.open(report)
        if (open.isNotEmpty()) {
            throw ImportException(
                "import/$name.import.json has open questions, so nothing was generated. Answer them in that file, run the " +
                    "import again and then --generate:\n" + open.joinToString("\n") { "- $it" },
            )
        }
        val database = databaseOf(app)
        if (database != null && database != report.database) {
            throw ImportException(
                "the report is of a ${report.database} database and the application runs on $database: the module reads " +
                    "the tables through the application's own connection",
            )
        }
        val names = ModuleNames(name, app)
        val exists = workingDirectory.resolve("modules/${names.kebab}").exists()
        val recordFile = workingDirectory.resolve(GeneratedRecord.path(name))
        // A record without its module is of code that was moved away: the module is generated anew.
        val record = if (exists && recordFile.exists()) GeneratedRecord.parse(recordFile.readText(), GeneratedRecord.path(name)) else null
        if (exists && record == null) {
            throw ImportException(
                "the module $name exists (modules/${names.kebab}) and there is no ${GeneratedRecord.path(name)} that says what " +
                    "of it was generated: a module is never rewritten without that, so nothing of it is changed",
            )
        }
        // The screens are asked for: the web project and Node.js are there before anything is written.
        if (args.flag("ui")) uiProblem(app)?.let { throw ImportException(it) }
        val model = ImportModel.build(report)
        val others = referred(app, model)
        val (reports, noTest) = reports(app, model)

        val tests = reports?.let { ImportTestGenerator(app, names, model, it, Isolation.seeded(app)).files() }.orEmpty()

        fun render(of: GenModule): Map<String, String> =
            rendered(
                of,
                names,
                others,
                if (of ===
                    model
                ) {
                    tests
                } else {
                    testsOf(app, names, of, reports)
                },
            )

        var added = model.entities
        var update: Update? = null
        if (record == null) {
            write(plan, model, names, others)
            tests.forEach { plan.add(it.path, it.text.toByteArray()) }
        } else {
            val before = oldModel(record)
            added = model.entities.filter { entity -> before == null || before.entities.none { it.name == entity.name } }
            SchemaChanges.compare(record.report(), report, generated = true).filter { it.stop }.forEach {
                plan.steps += ReportStep("change", it.what, "stop", it.means)
            }
            val old = before?.let { runCatching { render(it) }.getOrNull() }
            update = Update(workingDirectory, record, plan).also { it.run(render(model), old) }
        }
        wiring(plan, names)
        ImportModel.unreachable(report).forEach {
            plan.steps +=
                ReportStep(
                    "check",
                    it.column,
                    "skipped",
                    "refers to the table ${it.table}, which has no entity: the module has no property for it",
                )
        }
        val unchecked = servedPaths(app, names, added)
        val readiness = liveness(app)
        val generatedFiles = if (record == null) render(model).keys else emptySet()
        plan.commit(COMMAND)?.let { return it }
        if (!args.dryRun) {
            val files =
                update?.finish() ?: generatedFiles.associateWith { path ->
                    val hash = GeneratedRecord.hash(workingDirectory.resolve(path).readText())
                    GeneratedFile(hash, hash)
                }
            Files.writeString(
                recordFile.also { Files.createDirectories(it.parent) },
                GeneratedRecord(1, ReportJson.write(report), files).toJson(),
            )
            plan.steps += ReportStep("edit", GeneratedRecord.path(name), "done", "what was generated, for the next run")
        }
        val next = next(app, names, report, listOfNotNull(noTest, readiness, unchecked))
        // Screens that exist are a person's to keep: only a new entity gets them.
        if (args.flag("ui")) {
            val stale = if (record == null) null else staleScreens(names, model.entities - added.toSet())
            return screens(app, names, added, next + listOfNotNull(stale))
        }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    // A new entity takes a path that no other module serves, the installed add-ons included, as with entity add. Returns
    // why the installed modules were not read, where they were not.
    private fun servedPaths(
        app: Application,
        names: ModuleNames,
        added: List<GenEntity>,
    ): String? {
        val result =
            tool.servedPaths(app.root).check(added.map { ApiNames.apiPath(it.plural) }, args.dryRun, names.kebab) {
                "Give that entity another name or plural in import/${names.pascal}.import.json and run the import again"
            }
        result.problem?.let { throw ImportException(it) }
        return result.unchecked
    }

    // Screens are written once. Where the definition of an entity that has them changed in this run, they show what it was:
    // say so, and how to write them again.
    private fun staleScreens(
        names: ModuleNames,
        kept: List<GenEntity>,
    ): String? {
        val changed =
            kept
                .map { it.name to EntityDefinitions.path(names, it.name) }
                .filter { (_, path) -> plan.steps.any { it.action == "edit" && it.status != "skipped" && it.target == path } }
        if (changed.isEmpty()) return null
        return "The screens of ${changed.joinToString { it.first }} are left as they are, although what defines them changed. " +
            "To write them again, run for each `npx --yes --package ${tool.packageSpec} eolent-web screens --definition " +
            "<definition> --web ${WebCommand.WEB}`, delete the files that it names as different and that you have not " +
            "changed, and run it again. Definitions: ${changed.joinToString { it.second }}"
    }

    private fun uiProblem(app: Application): String? =
        when {
            !Files.isRegularFile(app.root.resolve(WebCommand.WEB).resolve("package.json")) -> {
                "--ui writes the screens into the web project, and there is none in ${WebCommand.WEB}/: eolent web add first"
            }

            args.dryRun -> {
                null
            }

            else -> {
                tool.nodeProblem(app.root)
            }
        }

    // After the backend's files: each entity's screens in the web project, written by eolent-web from its definition.
    private fun screens(
        app: Application,
        names: ModuleNames,
        added: List<GenEntity>,
        next: List<String>,
    ): Report {
        val steps = plan.steps.toMutableList()
        var error: String? = null
        if (args.dryRun) {
            val entities = added.joinToString { it.name }
            val what = "the screens of $entities in ${WebCommand.WEB}/"
            steps += ReportStep("run", "eolent-web screens (${tool.packageSpec})", "planned", what)
        } else {
            for (entity in added) {
                val arguments = listOf("--definition", EntityDefinitions.path(names, entity.name), "--web", WebCommand.WEB)
                val (ran, failed) = tool.run("screens", arguments, app.root)
                steps += ran
                error = failed
                if (failed != null) break
            }
        }
        val ui = listOf("eolent web sync", "cd ${WebCommand.WEB} && npm run typecheck && npm test")
        // The backend's files are written either way; a failed screens step says so and can be repeated.
        return Report(COMMAND, ok = error == null, dryRun = args.dryRun, steps = steps, error = error, next = next + ui)
    }

    private fun read(module: String): ImportReport? {
        val file = workingDirectory.resolve("import/$module.import.json")
        if (!file.exists()) return null
        val report = ReportJson.read(file.readText(), "import/$module.import.json")
        if (report.module != module) throw ImportException("import/$module.import.json is the report of the module ${report.module}")
        return report
    }

    private fun databaseOf(app: Application): String? {
        val properties = app.root.resolve("src/main/resources/application.properties")
        if (!properties.exists()) return null
        val text = properties.readText()
        return when {
            "jdbc:mysql:" in text -> DbKind.MYSQL.provider
            "jdbc:postgresql:" in text -> DbKind.POSTGRESQL.provider
            else -> null
        }
    }

    // The modules the model refers to, each of which must have been generated: its contracts give the identifiers.
    private fun referred(
        app: Application,
        model: GenModule,
    ): Map<String, ModuleNames> =
        model.entities
            .flatMap { it.references }
            .filter { it.module != null }
            .map { it.module!! to it.entity }
            .distinct()
            .associate { (other, entity) ->
                val names = ModuleNames(other, app)
                val lookup = "modules/${names.kebab}/${names.kebab}-contracts/src/main/kotlin/${names.pkg.replace(
                    '.',
                    '/',
                )}/contracts/${entity}Lookup.kt"
                if (!workingDirectory.resolve(lookup).exists()) {
                    throw ImportException(
                        "${model.name} refers to $entity of the module $other, which has no $lookup: generate it first " +
                            "(eolent db import --module $other --generate)",
                    )
                }
                other to names
            }

    // The reports of the modules it refers to, directly or not, for the test's tables; without one, why there is no test.
    @Suppress("ThrowsCount", "LoopWithTooManyJumpStatements", "SwallowedException")
    private fun reports(
        app: Application,
        model: GenModule,
    ): Pair<List<Pair<GenModule, ModuleNames>>?, String?> {
        val found = linkedMapOf<String, Pair<GenModule, ModuleNames>>()
        val wanted = ArrayDeque(model.otherModules)
        var missing: String? = null
        while (wanted.isNotEmpty()) {
            val other = wanted.removeFirst()
            if (other == model.name || other in found) continue
            val report = read(other)
            if (report == null) {
                missing = "no test was generated: there is no import/$other.import.json to make the tables of the module $other from"
                continue
            }
            val open = ImportModel.open(report)
            if (open.isNotEmpty() || report.database != model.report.database) {
                val why = open.firstOrNull() ?: "it is of a ${report.database} database"
                throw ImportException("import/$other.import.json cannot be used, so nothing was generated: $why")
            }
            val built =
                try {
                    ImportModel.build(report)
                } catch (exception: ImportException) {
                    throw ImportException("import/$other.import.json cannot be used, so nothing was generated: ${exception.message}")
                }
            found[other] = built to ModuleNames(other, app)
            wanted.addAll(built.otherModules)
        }
        // A referred module's tables come before those of the one that refers to it.
        return if (missing != null) null to missing else found.values.reversed() to null
    }

    // The model of the report the module was generated from; null when this version of the command line cannot make it.
    private fun oldModel(record: GeneratedRecord): GenModule? = runCatching { ImportModel.build(record.report()) }.getOrNull()

    private fun testsOf(
        app: Application,
        names: ModuleNames,
        model: GenModule,
        reports: List<Pair<GenModule, ModuleNames>>?,
    ): List<GenFile> = reports?.let { ImportTestGenerator(app, names, model, it, Isolation.seeded(app)).files() }.orEmpty()

    // Every file of the module as the generator makes it, planned against an empty folder so that no file of the
    // application counts as there. What [write] changes with [append] are files the template has planned; only one that
    // the template did not write would be read from the application.
    private fun rendered(
        model: GenModule,
        names: ModuleNames,
        others: Map<String, ModuleNames>,
        tests: List<GenFile>,
    ): Map<String, String> {
        val empty = Files.createTempDirectory("eolent-generate")
        try {
            val render = FilePlan(empty, dryRun = true)
            write(render, model, names, others)
            tests.forEach { render.add(it.path, it.text.toByteArray()) }
            return render.contents().mapValues { it.value.toString(Charsets.UTF_8) }
        } finally {
            Files.delete(empty)
        }
    }

    private fun write(
        target: FilePlan,
        model: GenModule,
        names: ModuleNames,
        others: Map<String, ModuleNames>,
    ) {
        target.template("module", TemplateEngine(names.values()))
        if (others.isNotEmpty()) {
            val contracts = others.values.map { "    api(project(\":modules:${it.kebab}:${it.kebab}-contracts\"))" }
            append(
                target,
                "modules/${names.kebab}/${names.kebab}-infrastructure/build.gradle.kts",
                "the contracts of the modules it refers to",
            ) { text ->
                text.trimEnd().removeSuffix("}") + contracts.joinToString("") { "$it\n" } + "}\n"
            }
        }
        if (model.entities.any { entity -> entity.number?.column?.asText == true }) {
            // The pattern of the number shows in the API's description; nothing validates with it, so the annotations
            // alone are enough and no implementation of Bean Validation is added.
            append(
                target,
                "modules/${names.kebab}/${names.kebab}-application/build.gradle.kts",
                "the annotation of a 64-bit number",
            ) { text ->
                text.trimEnd().removeSuffix("}") + "    implementation(\"jakarta.validation:jakarta.validation-api\")\n}\n"
            }
        }
        val descriptions = ImportDescriptions(model, names, others)
        append(target, "modules/${names.kebab}/AGENTS.md", "what an imported module is") { it + descriptions.guide() }
        target.add(workingDirectory.relativize(names.manifest).toString().replace('\\', '/'), descriptions.manifest(target))
        model.entities.forEach { target.add(EntityDefinitions.path(names, it.name), descriptions.definition(it)) }
        ImportGenerator(model, names, others).files().forEach { target.add(it.path, it.text.toByteArray()) }
    }

    // The lines of the application's own build files that add the module; a second run finds them there.
    private fun wiring(
        target: FilePlan,
        names: ModuleNames,
    ) {
        val includes =
            listOf("domain", "contracts", "application", "infrastructure", "api", "").map { layer ->
                "include(\":modules:${names.kebab}:${names.kebab}${if (layer.isEmpty()) "" else "-$layer"}\")"
            }
        target.anchored(SETTINGS, ModuleAdd.SETTINGS_ANCHOR, includes)
        target.anchored(
            BUILD,
            ModuleAdd.BUILD_ANCHOR,
            listOf("    implementation(project(\":modules:${names.kebab}:${names.kebab}\"))"),
        )
    }

    // A change of a file that the module template writes in the same run.
    private fun append(
        plan: FilePlan,
        path: String,
        detail: String,
        change: (String) -> String,
    ) {
        val file = workingDirectory.resolve(path)
        val text = plan.planned(path)?.toString(Charsets.UTF_8) ?: if (Files.isRegularFile(file)) file.readText() else return
        plan.edit(path, change(text).toByteArray(), detail)
    }

    private fun next(
        app: Application,
        names: ModuleNames,
        report: ImportReport,
        warnings: List<String>,
    ): List<String> =
        buildList {
            val adopt = "import/${report.module}.adopt.${report.database}.sql"
            add(
                "`eolent db adopt --module ${report.module} --apply` runs $adopt on the database (--rollback --apply runs " +
                    "${adopt.replace(".adopt.", ".rollback.")}, which removes what it added)",
            )
            boundTenant(app, names)?.let(::add)
            addAll(warnings)
            add("./gradlew build    (the generated test runs on a real database, over tables made from the report)")
            val actions = if (report.entities.any { it.writing.enabled }) "Read, .Create and .Update" else "Read"
            add("grant ${report.module}.<Plural>.$actions to the roles that need it")
            add(ImportGenerator.NOTICE)
        }

    // The application's own test asks /health/ready on an empty database, and readiness now asks for the other application's
    // tables there: it asks /health/live instead. A test that was changed by hand is left, with a word about it.
    private fun liveness(app: Application): String? {
        val folder = "src/test/kotlin/${app.pkg.replace('.', '/')}"
        val tests =
            workingDirectory
                .resolve(folder)
                .toFile()
                .listFiles()
                .orEmpty()
                .filter { it.name.endsWith("ApplicationTest.kt") }
        for (test in tests) {
            val text = test.readText()
            if (READY_TEST in text) {
                val detail = "asks /health/live: /health/ready also asks for the imported tables, which its empty database lacks"
                plan.edit("$folder/${test.name}", text.replace(READY_TEST, LIVE_TEST).toByteArray(), detail)
                return null
            }
        }
        val texts = tests.map { it.readText() }
        if (texts.any { LIVE_TEST in it } || texts.none { "/health/ready" in it }) return null
        return "a test that asks /health/ready on an empty database fails now: readiness also asks for the imported tables"
    }

    // The setting that a multi application still lacks, with the line to add; the host does not start without it.
    private fun boundTenant(
        app: Application,
        names: ModuleNames,
    ): String? {
        if (app.single) return null
        val setting = "eolent.bound-tenants.${names.kebab}"
        val files =
            listOf("application.properties", "application-dev.properties")
                .map { app.root.resolve("src/main/resources/$it") }
                .filter { it.exists() }
                .map { it.readText() }
        if (files.any { text -> text.lines().any { it.trim().startsWith("$setting=") } }) return null
        val development =
            files
                .flatMap { it.lines() }
                .firstOrNull { it.startsWith("eolent.tenants.seed[0].id=") }
                ?.substringAfter('=')
                ?.trim()
        val line = "$setting=" + (development ?: "<the tenant's id>")
        val where = if (development != null) "src/main/resources/application-dev.properties" else "application.properties"
        return "the host does not start without the module's bound tenant, and the application's test, which runs with the " +
            "dev profile, fails without it too: add the line $line to $where (every deployment names its own)"
    }

    private companion object {
        const val COMMAND = "db import"
        const val SETTINGS = "settings.gradle.kts"
        const val BUILD = "build.gradle.kts"
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val ALLOWED = setOf("--module", "--generate", "--ui", "--json", "--dry-run")

        /** The test that `eolent new` writes, and what it becomes. */
        val READY_TEST =
            """
            |        fun `the host is ready`() {
            |            client.get().uri("/health/ready").exchange().expectStatus().isOk
            |        }
            """.trimMargin()
        val LIVE_TEST =
            """
            |        fun `the host answers`() {
            |            // Not /health/ready: it also asks for the tables of the other application, which this database lacks.
            |            client.get().uri("/health/live").exchange().expectStatus().isOk
            |        }
            """.trimMargin()
    }
}
