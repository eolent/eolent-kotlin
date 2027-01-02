package com.eolentislabs.eolent.cli

import com.eolentislabs.eolent.cli.db.Naming
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.io.path.name
import kotlin.io.path.readText

// The shortest naming field that takes the names of the generated test of a paged search.
private const val PAGED_NAME = 6

/** The application in the current folder, from the eolent.json that `eolent new` wrote. */
internal data class Application(
    val root: Path,
    val name: String,
    val pkg: String,
    /** `single` or `multi` (eolent.json); an application made before the modes is `multi`. */
    val tenancy: String = "multi",
) {
    val single: Boolean get() = tenancy == "single"

    companion object {
        const val NOT_AN_APPLICATION =
            "the current folder is not a Kotlin application made with eolent new (no eolent.json with stack kotlin, name and package)"

        fun at(folder: Path): Application? {
            val marker = folder.resolve("eolent.json")
            if (!Files.isRegularFile(marker)) return null
            val json = runCatching { JsonMapper.builder().build().readTree(Files.readString(marker)) }.getOrNull() ?: return null
            if (json["stack"]?.asString() != "kotlin") return null
            return Application(
                folder,
                json["name"]?.asString() ?: return null,
                json["package"]?.asString() ?: return null,
                json["tenancy"]?.asString() ?: "multi",
            )
        }
    }
}

/** A module of an application: its names, as `module add` derives them from the PascalCase name. */
internal data class ModuleNames(
    val pascal: String,
    val app: Application,
) {
    val kebab: String = EntityNames.words(pascal).joinToString("-")
    val pkg: String = "${app.pkg}.${EntityNames.words(pascal).joinToString("")}"
    val manifest: Path = app.root.resolve("modules/$kebab/$kebab-api/src/main/resources/META-INF/eolent/modules/$kebab/module.json")

    fun values(): Map<String, String> =
        mapOf(
            "Module" to pascal,
            "module" to kebab,
            "moduleName" to kebab,
            "Package" to pkg,
            "PackagePath" to pkg.replace('.', '/'),
            "AppName" to app.name,
            "AppPackage" to app.pkg,
            "AppPackagePath" to app.pkg.replace('.', '/'),
        )
}

/**
 * The files a command writes, checked first: a file that is already the same is `skipped`, one with other content stops
 * the command before anything is written (never overwritten), a new one is written.
 */
internal class FilePlan(
    private val root: Path,
    private val dryRun: Boolean,
) {
    // Each file with the index of its step: a guide kept as it is has a step and no file.
    private val files = mutableListOf<Triple<String, ByteArray, Int>>()
    val steps = mutableListOf<ReportStep>()

    // Each file to delete with the index of its step.
    private val removals = mutableListOf<Pair<String, Int>>()

    /** A new file. With [whenMissing] (a guide its author is asked to edit) an existing one is kept as it is. */
    fun add(
        path: String,
        content: ByteArray,
        whenMissing: Boolean = false,
    ) {
        val file = root.resolve(path)
        val exists = Files.exists(file)
        steps +=
            when {
                !exists -> ReportStep("edit", path, if (dryRun) "planned" else "done")
                Files.readAllBytes(file).contentEquals(content) -> ReportStep("edit", path, "skipped", "already the same")
                whenMissing -> ReportStep("edit", path, "skipped", "kept as it is (written only when missing)")
                else -> ReportStep("edit", path, FAILED, "exists with other content; not overwritten")
            }
        if (!exists || !whenMissing) files += Triple(path, content, steps.lastIndex)
    }

    /** A file that may change (the manifest, the build files): written when [content] differs. */
    fun change(
        path: String,
        content: ByteArray,
        detail: String,
    ) {
        val file = root.resolve(path)
        val same = Files.exists(file) && Files.readAllBytes(file).contentEquals(content)
        steps +=
            ReportStep(
                "edit",
                path,
                if (same) {
                    "skipped"
                } else if (dryRun) {
                    "planned"
                } else {
                    "done"
                },
                if (same) "already so" else detail,
            )
        files += Triple(path, content, steps.lastIndex)
    }

    /** A file that is there and is to go: deleted by [commit], like every other write only when nothing is in conflict. */
    fun remove(
        path: String,
        detail: String,
    ) {
        steps += ReportStep("edit", path, if (dryRun) "planned" else "done", detail)
        removals += path to steps.lastIndex
    }

    /** Every new file of this plan with what it writes there, in the order of the plan. */
    fun contents(): Map<String, ByteArray> = files.filter { steps[it.third].status != "skipped" }.associate { it.first to it.second }

    /** The content this plan writes to [path], or null when it writes nothing there. */
    fun planned(path: String): ByteArray? = files.lastOrNull { it.first == path && steps[it.third].status != "skipped" }?.second

    /**
     * A change of a file this plan may already write (the module's guide, written by the template in the same run): the
     * planned content is replaced, else the file on disk is changed.
     */
    fun edit(
        path: String,
        content: ByteArray,
        detail: String,
    ) {
        val at = files.indexOfLast { it.first == path && steps[it.third].status != "skipped" }
        if (at >= 0) files[at] = files[at].copy(second = content) else change(path, content, detail)
    }

    fun fail(
        path: String,
        detail: String,
    ) {
        steps += ReportStep("edit", path, FAILED, detail)
    }

    val conflicts: Int get() = steps.count { it.status == FAILED }

    /** Adds [lines] below the line [anchor] that `eolent new` wrote into [file], unless they are there. */
    fun anchored(
        file: String,
        anchor: String,
        lines: List<String>,
    ) {
        val path = root.resolve(file)
        if (!Files.isRegularFile(path)) return fail(file, "$file is missing")
        val text = Files.readString(path)
        if (lines.all { it in text.lines() }) return change(file, text.toByteArray(), "")
        if (text.lines().none { it.trim() == anchor }) {
            return fail(file, "$file has no line '$anchor': add these lines by hand: ${lines.joinToString("; ")}")
        }
        val missing = lines.filter { it !in text.lines() }
        val result = text.lines().flatMap { line -> if (line.trim() == anchor) listOf(line) + missing else listOf(line) }.joinToString("\n")
        change(file, result.toByteArray(), "the module's lines below '$anchor'")
    }

    fun template(
        name: String,
        engine: TemplateEngine,
    ) {
        Templates.index(name).forEach { path ->
            val target = engine.render(path).removeSuffix(".tmpl")
            add(
                target,
                engine.render(String(Templates.resource("${Templates.ROOT}/$name/$path"), Charsets.UTF_8)).toByteArray(),
                // A module's guides ask their author to fill them in: a repeat keeps them as they are.
                whenMissing = name == "module" && target.substringAfterLast('/') in GUIDES,
            )
        }
    }

    /** Writes every file whose step is `done`, or reports the conflicts with nothing written. */
    fun commit(command: String): Report? {
        if (conflicts > 0) {
            val notWritten =
                steps.map {
                    if (it.status ==
                        "done"
                    ) {
                        it.copy(status = "planned", detail = "not written: a conflict stopped the command")
                    } else {
                        it
                    }
                }
            val reason = steps.first { it.status == FAILED }.detail
            return Report(command, ok = false, dryRun = dryRun, steps = notWritten, error = "$reason; nothing was written")
        }
        if (!dryRun) {
            files.filter { steps[it.third].status == "done" }.forEach { (file, content, _) ->
                val path = root.resolve(file)
                Files.createDirectories(path.parent)
                Files.write(path, content)
            }
            removals.filter { steps[it.second].status == "done" }.forEach { Files.delete(root.resolve(it.first)) }
        }
        return null
    }

    companion object {
        const val FAILED = "failed"
        private val GUIDES = setOf("AGENTS.md", "llms.txt", "module-guide.md")
    }
}

/**
 * `eolent module add <Name> --entity <Entity> [--plural <Plural>] [--field ...]`: a module in `modules/<name>/` (the
 * five layers of hub ADR 0004 as Gradle projects, wired into `settings.gradle.kts` and the host below the lines `eolent
 * new` wrote for that, and its manifest), with its first entity as `entity add` writes it.
 */
internal class ModuleAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool? = null,
) {
    fun run(): Report {
        val name = args.positional.getOrNull(2)
        val problem =
            when {
                name == null -> "give the module's name: eolent module add <Name> --entity <Entity>"
                !name.matches(PASCAL) -> "the module name '$name' must be PascalCase (letters and digits, a capital first)"
                args.option("entity") == null -> "give the module's first entity: --entity <Entity>"
                args.option("lines-of") != null -> "give --lines-of to eolent entity add, once the record is there"
                args.option("number") != null -> "--number is an option of entity add: add the module, then a numbered entity"
                args.positional.size > WORDS -> "unexpected '${args.positional[WORDS]}'"
                else -> null
            }
        if (problem != null) return failed(problem)
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val module = ModuleNames(name!!, app)
        val plan = FilePlan(workingDirectory, args.dryRun)
        plan.template("module", TemplateEngine(module.values()))
        val includes =
            listOf("domain", "contracts", "application", "infrastructure", "api", "").map { layer ->
                "include(\":modules:${module.kebab}:${module.kebab}${if (layer.isEmpty()) "" else "-$layer"}\")"
            }
        plan.anchored("settings.gradle.kts", SETTINGS_ANCHOR, includes)
        plan.anchored(
            "build.gradle.kts",
            BUILD_ANCHOR,
            listOf("    implementation(project(\":modules:${module.kebab}:${module.kebab}\"))"),
        )
        // A new module starts from an empty manifest; a repeat extends the one it wrote.
        val manifest = if (Files.exists(module.manifest)) null else Manifests.empty(module)
        return EntityAdd(args, workingDirectory, module, manifest, plan, COMMAND, tool).run()
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    companion object {
        private const val COMMAND = "module add"

        /** `module`, `add`, the name. */
        private const val WORDS = 3
        const val SETTINGS_ANCHOR = "// The modules of this application (eolent module add writes their includes below this line)."
        const val BUILD_ANCHOR = "// The modules of this application (eolent module add writes one line per module below this one)."
        private val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/**
 * `eolent entity add <Entity> --module <Module> [--plural <Plural>] [--field name:type[:options]...]`: an entity in an
 * existing module: its files in every layer, the migration for both databases' folders with the next free version, a
 * test, and its permissions, entity and four operations in the module's manifest.
 */
@Suppress("TooManyFunctions", "LargeClass") // The one command that writes an entity's files.
internal class EntityAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val knownModule: ModuleNames? = null,
    private val newManifest: ObjectNode? = null,
    private val plan: FilePlan = FilePlan(workingDirectory, args.dryRun),
    private val command: String = COMMAND,
    private val tool: WebTool? = null,
) {
    // The entities a reference points at whose definition was missing, described from the manifest instead.
    private val guessed = mutableListOf<String>()
    private val operations = EntityOperations.of(args)
    private val lookup = args.flag("lookup")
    private val owned = args.option("owned")
    private val attachments = args.flag("attachments")
    private var attachmentsNext: List<String> = emptyList()
    private val history = args.flag("history")
    private var historyNext: List<String> = emptyList()
    private val bulk = args.flag("bulk")
    private var bulkNext: List<String> = emptyList()
    private var imported = AddedImport()

    /**
     * The plural an entity that is there already was written with: the default is for a new entity only. It is in the
     * entity's definition; where that file is gone, the controller that lists the entity has it in its name.
     */
    private fun recordedPlural(entity: String): String? {
        val app = knownModule?.app ?: Application.at(workingDirectory) ?: return null
        val module = knownModule ?: args.option("module")?.let { ModuleNames(it, app) } ?: return null
        if (!entity.all(Char::isLetterOrDigit)) return null
        val definition = workingDirectory.resolve(EntityDefinitions.path(module, entity))
        if (Files.isRegularFile(definition)) return Manifests.read(definition)?.get("plural")?.asString()
        val api = app.root.resolve("modules/${module.kebab}/${module.kebab}-api/src/main/kotlin/${module.pkg.replace('.', '/')}/api")
        if (!Files.isDirectory(api)) return null
        val controllers = Files.list(api).use { files -> files.filter { it.name.endsWith("Controller.kt") }.sorted().toList() }
        // A list of an entity with long text answers items of its own.
        val listed = listOf("): ListPage<$entity> ", "): ListPage<${entity}ListItem> ")
        return controllers
            .firstOrNull { controller -> controller.readText().let { text -> listed.any { it in text } } }
            ?.name
            ?.removeSuffix("Controller.kt")
    }

    @Suppress("CyclomaticComplexMethod")
    fun run(): Report {
        val entity = if (command == COMMAND) args.positional.getOrNull(2) else args.option("entity")
        val plural = args.option("plural") ?: entity?.let { recordedPlural(it) ?: Naming.plural(it) }
        val (fields, key, fieldProblem) = fieldsAndKey()
        val (rows, rowProblem) = Lookups.rows(args.options("row"))
        val problem = problem(entity, plural, fieldProblem ?: rowProblem)
        if (problem != null) return failed(problem)
        val module =
            knownModule ?: run {
                val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
                ModuleNames(args.option("module")!!, app)
            }
        val manifest =
            newManifest ?: Manifests.read(module.manifest)
                ?: return failed(
                    "there is no module ${module.pascal} (no ${workingDirectory.relativize(
                        module.manifest,
                    )}): eolent module add ${module.pascal} first",
                )
        indexProblem(module, entity!!, key, fields)?.let { return failed(it) }
        val paths = servedPaths(module, manifest, entity, plural!!)
        paths?.problem?.let { return failed(it) }
        val code = EntityCode(entity, fields, ApiRoute.of(manifest, entity, plural), key, owned)
        val (definition, definitionProblem) = definition(module, manifest, entity, plural, code, fields)
        if (definitionProblem != null) return failed(definitionProblem)
        val definitionPath = EntityDefinitions.path(module, entity)
        // The default of --import is for a new entity only: a repeat of entity add keeps what the entity has.
        val isNew = !Files.exists(workingDirectory.resolve(definitionPath))
        val isolationSeeded = Isolation.seeded(module.app)
        val importInto = definition.takeIf { wantsImport(isNew) }
        planFiles(module, manifest, entity, plural, code, rows, isolationSeeded, importInto, definition!!)?.let { return failed(it) }
        EntityKeys.noteMirror(plan, workingDirectory, module, entity, key, operations)
        owned?.let { EntityKeys.noteOwned(plan, workingDirectory, module, entity, plural, it) }
        val guesses = guesses(module, definitionPath)
        planDefinition(definitionPath, definition)
        plan.commit(command)?.let { return it }
        val next =
            (
                guesses +
                    next(
                        module,
                        plural,
                        isolationSeeded,
                        module.app,
                    ) + EntityKeys.next(entity, key, operations) + attachmentsNext + historyNext + bulkNext + imported.next +
                    jsonNote(entity, fields) + listOfNotNull(paths?.unchecked)
            ).distinct()
        return finished(module, entity, definitionPath, next)
    }

    // The report of what was written, after the screens where --ui asks for them.
    private fun finished(
        module: ModuleNames,
        entity: String,
        definitionPath: String,
        next: List<String>,
    ): Report =
        if (args.flag("ui")) {
            screens(module, entity, definitionPath, next)
        } else {
            Report(command, ok = true, dryRun = args.dryRun, steps = plan.steps + imported.steps, error = null, next = next)
        }

    // The fields with --server, --owned and --number applied, and the key; or the problem of the first step that failed.
    private fun fieldsAndKey(): EntityKeys.Read {
        val parsed = queriedFields()
        val ownedProblem = if (parsed.second == null) ownedProblem(parsed.first) else null
        val read =
            when {
                parsed.second != null || ownedProblem != null -> EntityKeys.Read(emptyList(), null, parsed.second ?: ownedProblem)
                owned != null -> EntityKeys.read(parsed.first + EntityField.ownerOf(owned) to null, args, lookup)
                else -> EntityKeys.read(parsed, args, lookup)
            }
        if (read.problem != null) return read
        val (fields, numberProblem) = EntityNumber.add(read.fields, args, lookup)
        return EntityKeys.Read(fields, read.key, numberProblem)
    }

    // What to check in the definition when another entity's was missing.
    private fun guesses(
        module: ModuleNames,
        definitionPath: String,
    ): List<String> =
        guessed.map {
            "check the picker names of $it in $definitionPath (no ${EntityDefinitions.path(module, it)}: " +
                "its list's path came from the manifest and its naming field is assumed to be name) before --ui"
        }

    // A new entity takes a path that no other module serves, the installed add-ons included.
    private fun servedPaths(
        module: ModuleNames,
        manifest: JsonNode,
        entity: String,
        plural: String,
    ): ServedPaths.Result? =
        tool
            ?.takeUnless { Manifests.hasEntity(manifest, entity) }
            ?.servedPaths(module.app.root)
            ?.check(ApiRoute.of(manifest, entity, plural).path, args.dryRun)

    /** What to do next, after the files are written. */
    private fun next(
        module: ModuleNames,
        plural: String,
        isolationSeeded: Isolation.Seeded,
        app: Application,
    ): List<String> =
        listOfNotNull(Isolation.hint(app, isolationSeeded)) +
            listOf(
                "./gradlew build    (the generated test runs on a real database)",
                "grant ${operations.permissions().joinToString { "${module.pascal}.$plural.$it" }} to the roles that need them",
            ) + ownedNext(module, plural)

    private fun ownedNext(
        module: ModuleNames,
        plural: String,
    ): List<String> =
        when (owned) {
            null -> {
                emptyList()
            }

            EntityField.OWNED_PERSON -> {
                listOf(ownedGrants(module, plural))
            }

            else -> {
                listOf(
                    ownedGrants(module, plural),
                    "a person sees a row of ${module.pascal}.$plural through a department: create departments " +
                        "(POST /api/v1/departments) and add people (PUT /api/v1/departments/{departmentId}/members/{userId})",
                )
            }
        }

    private fun ownedGrants(
        module: ModuleNames,
        plural: String,
    ): String =
        "${module.pascal}.$plural.ReadAll and .WriteAll lift the owned rule (the tenant administrator holds both): " +
            "grant ReadAll only to roles that see every row, and WriteAll only together with ReadAll"

    // The refusals of --owned, checked before the fields are marked (--server names the owner column too).
    private fun ownedProblem(fields: List<EntityField>): String? {
        val rule = owned ?: return null
        val ownerField = if (rule in OWNED_RULES) EntityField.ownerOf(rule) else null
        return when {
            ownerField == null -> {
                "--owned is person (each person sees their own rows) or department (each person sees the rows of their departments)"
            }

            lookup -> {
                "a lookup is shared by everybody: --owned does not fit it"
            }

            rule == EntityField.OWNED_DEPARTMENT && !operations.create -> {
                "--owned department with --no-create: no client could name the department of a row; use --owned person, " +
                    "or leave out --no-create"
            }

            fields.any { it.name.equals(ownerField.name, ignoreCase = true) } -> {
                "--owned $rule adds the field ${ownerField.name} itself: remove the --field ${ownerField.name} of your own"
            }

            rule == EntityField.OWNED_DEPARTMENT && args.options("server").any { it.equals(ownerField.name, ignoreCase = true) } -> {
                "--owned department: the client names the department of a row, so ${ownerField.name} cannot be a --server field"
            }

            else -> {
                null
            }
        }
    }

    /** The entity's files from the template, and the manifest's and catalogs' changes. */
    private fun planFiles(
        module: ModuleNames,
        manifest: ObjectNode,
        entity: String,
        plural: String,
        code: EntityCode,
        rows: List<Pair<String, String>>,
        isolationSeeded: Isolation.Seeded,
        importInto: ObjectNode?,
        definition: ObjectNode,
    ): String? {
        val fields = code.fields
        val tests =
            ReferenceTests(ReferredEntity(entity, plural, fields, code.key?.field?.name, owned), module.pkg, operations.create) {
                DefinitionReader.referred(module, manifest, it)
            }
        val list = ListSpec(fields, code.name, code.key, lookup)
        val values =
            module.values() + names(module, entity, plural, code.route) + code.values() + operations.values() + tests.values() +
                KeyErrors.values(
                    module,
                    plural,
                    code.key,
                ) + Lookups.values(rows) +
                list.values(tableOf(module, entity)) +
                deletedValues(operations.softDelete) +
                ownedValues(module, plural, tests) + listItemValues(entity, fields, operations.softDelete)
        val isolation = Isolation.flags(isolationSeeded, operations)
        val lookupIsolation = setOfNotNull("LookupIsolation".takeIf { lookup && "Isolation" in isolation })
        plan.template("entity", TemplateEngine(values, flags(code, fields) + list.flags() + tests.flags() + isolation + lookupIsolation))
        Manifests.addEntity(manifest, module, entity, plural, code.route, operations, code.secrets.map { it.name }, owned)
        val keyTaken = code.key?.takeIf { operations.create || operations.update }?.let { KeyErrors(module, entity, plural, it) }
        keyTaken?.let { Manifests.addError(manifest, it.code, it.description) }
        if (attachments) {
            attachmentsNext =
                Attachments.plan(
                    plan,
                    workingDirectory,
                    module,
                    manifest,
                    entity,
                    plural,
                    ReferredEntity(entity, plural, fields, code.key?.field?.name, owned),
                    writeManifest = false,
                ) { DefinitionReader.referred(module, manifest, it) }
        }
        extraOperations(module, manifest, ReferredEntity(entity, plural, fields, code.key?.field?.name, owned), definition)
            ?.let { return it }
        ValueMessages.add(plan, manifest, module, plural, code.valueFields, keyTaken?.messages().orEmpty())
        if (importInto != null) {
            val own = ReferredEntity(entity, plural, fields, code.key?.field?.name, owned)
            val added = Imports(plan, workingDirectory, module, manifest).add(entity, importInto) { own }
            if (added.problem == null) {
                imported = added
            } else if (args.flag("import")) {
                return added.problem
            } else {
                imported =
                    AddedImport(steps = listOf(ReportStep("create", "the import of $entity", "skipped", "left out: ${added.problem}")))
            }
        }
        plan.change(
            workingDirectory.relativize(module.manifest).toString(),
            Manifests.text(manifest),
            "the entity $entity, its permissions and operations",
        )
        return null
    }

    // Asked for with --import; without a word on it, a new entity with screens and a create gets one.
    private fun wantsImport(isNew: Boolean): Boolean =
        when {
            args.flag("import") -> true
            args.flag("no-import") -> false
            else -> isNew && args.flag("ui") && operations.create
        }

    // A definition that says the same is left as it is, whatever the order of its properties: `import add` and
    // `attachments add` append theirs, and a repeat of this command keeps them.
    private fun planDefinition(
        path: String,
        definition: ObjectNode,
    ) {
        val file = workingDirectory.resolve(path)
        val there = runCatching { JsonMapper.builder().build().readTree(Files.readString(file)) }.getOrNull() as? ObjectNode
        there?.let { keep(it, definition) }
        // --attachments on an entity that exists: the files step marks its definition; no second write of the same file.
        if (attachments && there != null && there == definition.deepCopy().without("attachments")) return
        // --history likewise, when the files of the history are planned for an entity that exists.
        if (history && there != null && there == definition.deepCopy().without("history")) return
        // --bulk likewise.
        if (bulk && there != null && there == definition.deepCopy().without("bulk")) return
        plan.add(path, if (there == definition) Files.readAllBytes(file) else EntityDefinitions.text(definition))
    }

    // What other commands added to the definition that is there.
    private fun keep(
        there: ObjectNode,
        definition: ObjectNode,
    ) {
        if (there.get("import")?.asBoolean() == true) {
            definition.put("import", true)
            there.get("importKey")?.let { definition.put("importKey", it.asString()) }
        }
        if (there.get("attachments")?.asBoolean() == true) definition.put("attachments", true)
        if (there.get("history")?.asBoolean() == true) definition.put("history", true)
        there.get("bulk")?.let { definition.set("bulk", it) }
    }

    // The answer class of an entity with secrets says when and by whom a row was deleted, as the domain class does.
    private fun deletedValues(soft: Boolean): Map<String, String> =
        mapOf(
            "DeletedProperties" to if (soft) "\n" + SoftAnswer.PROPERTIES.trimEnd('\n') else "",
            "DeletedArguments" to if (soft) SoftAnswer.ARGUMENTS else "",
        )

    /**
     * The values of an owned entity's templates (empty for others): the permissions that lift the rule, the row class's base
     * and the owner column, and the create body of the generated test, which names the department it makes.
     */
    @Suppress("CyclomaticComplexMethod")
    private fun ownedValues(
        module: ModuleNames,
        plural: String,
        tests: ReferenceTests,
    ): Map<String, String> {
        val group = "${module.pascal}.$plural"
        val column = owned?.let { EntityField.ownerOf(it).column } ?: ""
        val base =
            when (owned) {
                EntityField.OWNED_PERSON -> "PersonOwnedEntity"
                EntityField.OWNED_DEPARTMENT -> "DepartmentOwnedEntity"
                else -> "TenantScopedEntity"
            }
        val variable = plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
        val fixed =
            mapOf(
                "ReadAll" to "$group.ReadAll",
                "WriteAll" to "$group.WriteAll",
                "ownerColumn" to column,
                "RowBase" to base,
                "DepartmentsArgument" to if (owned == EntityField.OWNED_DEPARTMENT) ", departments" else "",
                // An owned entity's rows are seen with no caller only as the system (the key test is the application's own code).
                "KeySystemOpen" to if (owned != null) "com.eolentislabs.eolent.kernel.access.RecordScopes.runAsSystem { " else "",
                "KeySystemClose" to if (owned != null) " }" else "",
                "ownerField" to (owned?.let { EntityField.ownerOf(it).name } ?: ""),
                // The test's administrator owns the rows it makes through the API; a row made by the application's code (no create
                // in the API) has no caller, so it is made as the system and has no owner.
                "OwnerExpected" to
                    when {
                        owned == EntityField.OWNED_DEPARTMENT -> "department"
                        owned != null && operations.create -> "DevTokens.ADMINISTRATOR"
                        else -> "null"
                    },
                "OwnedBody" to tests.values().getValue("TestCreateBody"),
                "NoCreateCall" to
                    if (owned == EntityField.OWNED_PERSON) {
                        "RecordScopes.runAsSystem { $variable.create(body) }"
                    } else {
                        "$variable.create(body)"
                    },
            )
        // The administrator of the test names the department it made (the test's `department`), as a client must.
        if (owned != EntityField.OWNED_DEPARTMENT) return fixed
        // An entity may have no required field of its own, so the body may start empty.
        val body = listOf(tests.values().getValue("TestCreateBody"), "\"departmentId\" to department").filter { it.isNotEmpty() }
        return fixed + ("TestCreateBody" to body.joinToString())
    }

    // The fields, marked with what --sortable and --filterable name.
    private fun queriedFields(): Pair<List<EntityField>, String?> {
        val (read, problem) = fields()
        if (problem != null) return read to problem
        return FieldQueries.markQueried(read, args.options("sortable"), args.options("filterable"))
    }

    /** The fields of `--field`, or a lookup's own (`--lookup`, which takes no `--field`; `--row` needs it). */
    private fun fields(): Pair<List<EntityField>, String?> =
        when {
            lookup && args.options("field").isNotEmpty() -> {
                emptyList<EntityField>() to "a lookup's fields are name, code and sortOrder: leave out --field"
            }

            lookup -> {
                Lookups.FIELDS to null
            }

            args.options("row").isNotEmpty() -> {
                emptyList<EntityField>() to "--row is a starting row of a lookup: give --lookup too"
            }

            else -> {
                EntityField.parseAll(args.options("field"))
            }
        }

    /** The template flags of what the entity has. */
    @Suppress("CyclomaticComplexMethod")
    private fun flags(
        code: EntityCode,
        fields: List<EntityField>,
    ): Set<String> {
        val references = code.references.isNotEmpty()
        val paged =
            operations.create && !lookup && code.key == null && code.name.free && (code.name.text?.length ?: 0) >= PAGED_NAME
        return keyFlags(code) + ownedFlags() + code.name.flags(operations.create) +
            setOfNotNull(
                "Lookup".takeIf { lookup },
                // The generated test names three rows alike and reads them a page at a time.
                "PagedSearch".takeIf { paged },
                "Secrets".takeIf { code.secrets.isNotEmpty() },
                // The controller declares a class of its own that needs the types of the fields.
                "OwnTypes".takeIf { code.secrets.isNotEmpty() || fields.any { it.unlisted } },
                "Json".takeIf { fields.any { it.type == FieldType.JSON } },
                // The answer of an entity with secrets is a class of the controller: it names the type itself.
                "JsonAnswer".takeIf { code.secrets.isNotEmpty() && fields.any { it.type == FieldType.JSON } },
                "SecretsTest".takeIf { code.secrets.isNotEmpty() && operations.create },
                "References".takeIf { references },
                "Filters".takeIf { references || owned != null },
                "CreateReferences".takeIf { references && operations.create },
                "CreateValues".takeIf { code.clientValueFields.isNotEmpty() && operations.create },
                "UpdateValues".takeIf { code.clientValueFields.isNotEmpty() && operations.update },
                "ValuesTest".takeIf { code.clientValueFields.isNotEmpty() && (operations.create || operations.update) },
                "CreateDefault".takeIf { code.clientFields.any { it.default != null } && operations.create },
                // Also set by RowName, for an entity whose test searches.
                "AssertTrue".takeIf {
                    paged || ((code.clientValueFields.isNotEmpty() || code.key != null) && (operations.create || operations.update))
                },
                "Remove".takeIf { code.key != null || operations.delete },
                "RemoveHard".takeIf { (code.key != null || operations.delete) && !operations.softDelete },
                "RemoveSoft".takeIf { (code.key != null || operations.delete) && operations.softDelete },
                "Numbered".takeIf { code.numberField != null },
            ) + operations.flags()
    }

    private fun ownedFlags(): Set<String> =
        setOfNotNull(
            "Owned".takeIf { owned != null },
            "OwnedPerson".takeIf { owned == EntityField.OWNED_PERSON },
            "OwnedDepartment".takeIf { owned == EntityField.OWNED_DEPARTMENT },
            "OwnedUpdate".takeIf { owned != null && operations.update },
            "Filtered".takeIf { owned != null },
            "OwnedDelete".takeIf { owned != null && operations.delete },
            "OwnedDepartmentUpdate".takeIf { owned == EntityField.OWNED_DEPARTMENT && operations.update },
        )

    // The flags of the natural key: its test and, where the API can write the key, the 409 for a repeat of it.
    private fun keyFlags(code: EntityCode): Set<String> {
        val keyTaken = code.key != null && (operations.create || operations.update)
        return setOfNotNull(
            "Key".takeIf { code.key != null },
            "KeyTaken".takeIf { keyTaken },
            "KeyTakenCreate".takeIf { keyTaken && operations.create },
            "KeyTakenNoCreate".takeIf { keyTaken && !operations.create },
            "KeyTakenUpdate".takeIf { keyTaken && operations.update },
            "KeyTakenOwned".takeIf { keyTaken && owned != null },
            "KeyMirror".takeIf { code.key != null && !keyTaken },
        )
    }

    // The definition on disk is the one this run writes: it is made with history already.
    private fun planHistory(
        module: ModuleNames,
        manifest: ObjectNode,
        referred: ReferredEntity,
        definition: ObjectNode,
    ) {
        historyNext =
            Histories.plan(
                plan,
                workingDirectory,
                module,
                manifest,
                referred.entity,
                referred.plural,
                referred,
                definition,
                tool?.historyProblem(),
                writeManifest = false,
            ) { DefinitionReader.referred(module, manifest, it) }
    }

    // --history and --bulk: the problem that stops the command, or null.
    private fun extraOperations(
        module: ModuleNames,
        manifest: ObjectNode,
        referred: ReferredEntity,
        definition: ObjectNode,
    ): String? {
        if (history) planHistory(module, manifest, referred, definition)
        return if (bulk) planBulk(module, manifest, referred, definition) else null
    }

    // The operations over many records, from the manifest and the definition this run makes; the problem that stops it.
    private fun planBulk(
        module: ModuleNames,
        manifest: ObjectNode,
        referred: ReferredEntity,
        definition: ObjectNode,
    ): String? {
        val (shape, problem) = Bulks.shape(module, manifest, referred.entity, definition)
        if (shape == null) return problem
        bulkNext =
            Bulks.plan(
                plan,
                workingDirectory,
                module,
                manifest,
                shape,
                referred,
                tool?.bulkProblem(),
                writeManifest = false,
            ) { DefinitionReader.referred(module, manifest, it) }
        if (tool?.bulkProblem() == null) definition.set("bulk", Bulks.block(shape))
        return null
    }

    // What the flags of the entity's extras add to its definition.
    private fun extras(definition: ObjectNode) {
        // A lookup: its references are a select of all its rows.
        if (lookup) definition.put("lookup", true)
        if (attachments) definition.put("attachments", true)
        if (history && tool?.historyProblem() == null) definition.put("history", true)
    }

    /** The entity's definition, or the problem that stops the command: a missing referenced entity, or --ui without its web project. */
    private fun definition(
        module: ModuleNames,
        manifest: ObjectNode,
        entity: String,
        plural: String,
        code: EntityCode,
        fields: List<EntityField>,
    ): Pair<ObjectNode?, String?> {
        fields.firstOrNull { it.reference == entity && it.required }?.let {
            return null to "\"${it.name}\" is a required reference to $entity itself: its first row could not be made; make it optional"
        }
        code.references.firstOrNull { it != entity && !Manifests.hasEntity(manifest, it) }?.let {
            return null to
                "a field refers to $it, which the module ${module.pascal} does not have (add it first, or refer to $entity itself)"
        }
        if (args.flag("ui") && code.secrets.isNotEmpty()) {
            return null to
                "the web screens have no write-only input yet, so --ui cannot write the screens of an entity with a secret field; leave out --ui"
        }
        AddOnReference
            .problem(module.app.root, { Manifests.hasEntity(manifest, it) }, entity, fields, args.flag("ui"))
            ?.let { return null to it }
        uiProblem(module.app)?.let { return null to it }
        if (args.flag("ui")) tool!!.addOnProblem(fields)?.let { return null to it }
        if (args.flag("ui")) tool!!.fieldsProblem(fields)?.let { return null to it }
        return EntityDefinitions.of(module, manifest, entity, plural, code, fields, operations, args.flag("ui"), guessed).also {
            it.first?.let(::extras)
        }
    }

    // An @eolent/web that does not know the type json writes no screens of the entity.
    private fun jsonNote(
        entity: String,
        fields: List<EntityField>,
    ): List<String> = listOfNotNull(tool?.jsonNote(entity, fields))

    /** With --ui, after the backend's files: the entity's screens in the web project, written by eolent-web. */
    private fun screens(
        module: ModuleNames,
        entity: String,
        definitionPath: String,
        next: List<String>,
    ): Report {
        if (args.dryRun) {
            val screens =
                ReportStep("run", "eolent-web screens (${tool!!.packageSpec})", "planned", "the screens of $entity in ${WebCommand.WEB}/")
            return Report(command, ok = true, dryRun = true, steps = plan.steps + imported.steps + screens, error = null, next = next)
        }
        val (steps, error) = tool!!.run("screens", listOf("--definition", definitionPath, "--web", WebCommand.WEB), module.app.root)
        val ui = listOf("eolent web sync", "cd ${WebCommand.WEB} && npm run typecheck && npm test")
        // The backend's files are written either way; a failed screens step says so and can be repeated.
        return Report(
            command,
            ok = error == null,
            dryRun = false,
            steps = plan.steps + imported.steps + steps,
            error = error,
            next =
                next + ui + tool.next,
        )
    }

    /** With --ui: the web project must be there, and Node.js to write the screens into it; checked before anything is written. */
    private fun uiProblem(app: Application): String? =
        when {
            !args.flag("ui") -> null

            !Files.isRegularFile(
                app.root.resolve(WebCommand.WEB).resolve("package.json"),
            ) -> "--ui writes the screens into the web project, and there is none in ${WebCommand.WEB}/: eolent web add first"

            args.dryRun -> null

            else -> tool!!.nodeProblem(app.root)
        }

    @Suppress("CyclomaticComplexMethod")
    private fun problem(
        entity: String?,
        plural: String?,
        fieldProblem: String?,
    ): String? =
        when {
            entity == null -> "give the entity: eolent entity add <Entity> --module <Module>"
            !entity.matches(PASCAL) -> "the entity '$entity' must be PascalCase"
            !plural!!.matches(PASCAL) -> "the plural '$plural' must be PascalCase"
            command == COMMAND && args.option("module") == null -> "give the module: --module <Module>"
            command == COMMAND && args.positional.size > WORDS -> "unexpected '${args.positional[WORDS]}'"
            args.flag("import") && args.flag("no-import") -> "give --import or --no-import, not both"
            args.option("total") != null -> "--total names what is computed from the lines of a record: give --lines-of too"
            attachments && !operations.update -> "$entity: ${Attachments.NEEDS_UPDATE}"
            history && !hasAudit() -> "a history is read from the audit log, and the host does not have the audit module"
            else -> fieldProblem ?: operations.problem(args) ?: nameProblem(entity, plural)
        }

    private fun hasAudit(): Boolean {
        val app = knownModule?.app ?: Application.at(workingDirectory) ?: return true
        val build = app.root.resolve("build.gradle.kts")
        return !Files.isRegularFile(build) || "libs.eolent.audit" in Files.readString(build)
    }

    // Only a new entity: one that exists keeps its name, whatever it is.
    private fun nameProblem(
        entity: String,
        plural: String,
    ): String? {
        val app = knownModule?.app ?: Application.at(workingDirectory) ?: return null
        val module = knownModule ?: ModuleNames(args.option("module")!!, app)
        return EntityNameCheck.problem(entity, plural).takeIf { !Files.exists(app.root.resolve(EntityDefinitions.path(module, entity))) }
    }

    private fun names(
        module: ModuleNames,
        entity: String,
        plural: String,
        route: ApiRoute,
    ): Map<String, String> {
        val table = tableOf(module, entity)
        return mapOf(
            "Entity" to entity,
            "entity" to route.variable,
            "entityWords" to EntityNames.words(entity).joinToString(" "),
            "Plural" to plural,
            "plural" to plural.replaceFirstChar { it.lowercase(Locale.ROOT) },
            "pluralWords" to EntityNames.words(plural).joinToString(" "),
            "path" to route.path,
            "operationPrefix" to EntityNames.camel(module.kebab) + plural,
            "table" to table,
            "MigrationVersion" to Migrations.version(workingDirectory, table).toString(),
        )
    }

    private fun tableOf(
        module: ModuleNames,
        entity: String,
    ) = (EntityNames.words(module.pascal) + EntityNames.words(entity)).joinToString("_")

    // The 409 for a repeated key compares the name of the unique index with the name the database reports. PostgreSQL cuts an
    // identifier at 63 bytes (and MySQL refuses one over 64 characters), so a longer name would be reported differently and the
    // client would get a 500 again: such a key is refused before anything is written, and so is such a number.
    private fun indexProblem(
        module: ModuleNames,
        entity: String,
        key: EntityKey?,
        fields: List<EntityField>,
    ): String? {
        val indexes = listOfNotNull(key?.let { "key" to it.field }, fields.firstOrNull { it.numbered }?.let { "number" to it })
        return indexes.firstNotNullOfOrNull { (kind, field) ->
            val index = "ux_${tableOf(module, entity)}_${field.column}"
            val bytes = index.toByteArray().size
            if (bytes <= MAX_INDEX_NAME) {
                null
            } else {
                "the unique index of the $kind ($index) would be $bytes bytes long, and a database name is at most " +
                    "$MAX_INDEX_NAME: use a shorter module name, entity name or $kind field name"
            }
        }
    }

    private fun failed(problem: String) = Report(command, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val MAX_INDEX_NAME = 63
        const val COMMAND = "entity add"

        /** `entity`, `add`, the name. */
        const val WORDS = 3
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val OWNED_RULES = setOf(EntityField.OWNED_PERSON, EntityField.OWNED_DEPARTMENT)
    }
}

/**
 * Which native operations an entity has: list and get always; create and update unless left out (`--no-create`,
 * `--no-update`: rows made or changed by something else, the use cases stay for the application's code); delete only
 * with `--delete`, gated by `<Module>.<Plural>.Delete` or the permission `--delete-permission` names.
 */
internal data class EntityOperations(
    val create: Boolean = true,
    val update: Boolean = true,
    val delete: Boolean = false,
    val deletePermission: String = DELETE,
    /** A delete keeps the row, hidden, until restored or purged (hub ADR 0039): the default of `--delete`, off with `--hard-delete`. */
    val softDelete: Boolean = false,
) {
    /** The last parts of the entity's permissions, Read first. */
    fun permissions(): List<String> =
        listOfNotNull(
            "Read",
            "Create".takeIf { create },
            "Update".takeIf { update },
            deletePermission.takeIf { delete },
            RESTORE.takeIf { softDelete },
            PURGE.takeIf { softDelete },
        )

    /** The template flags: each operation, Body (a request body), IfMatch (a precondition). */
    fun flags(): Set<String> =
        setOfNotNull(
            "Create".takeIf { create },
            "Update".takeIf { update },
            "Delete".takeIf { delete },
            "Soft".takeIf { softDelete },
            "Filtered".takeIf { softDelete },
            "Posts".takeIf { create || softDelete },
            "Body".takeIf { create || update },
            "IfMatch".takeIf { update || delete },
        )

    fun values(): Map<String, String> =
        mapOf(
            "DeletePermission" to deletePermission,
            "SoftFilter" to if (softDelete) ", ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)" else "",
            "OperationWords" to
                listOfNotNull("list", "create".takeIf { create }, "get", "change".takeIf { update }, "delete".takeIf { delete })
                    .let { it.dropLast(1).joinToString(", ") + " and " + it.last() },
        )

    fun problem(args: Args): String? {
        val named = args.option("delete-permission")
        return when {
            args.flag("hard-delete") && !delete -> "--hard-delete says how the delete works: give --delete too"

            named == null -> null

            !delete -> "--delete-permission names the permission of the delete operation: give --delete too"

            !named.matches(Regex("^[A-Z][A-Za-z0-9]*$")) -> "--delete-permission is one PascalCase word, like Moderate"

            named in
                setOf(
                    "Read",
                    "Create",
                    "Update",
                    RESTORE,
                    PURGE,
                )
            -> "--delete-permission $named is already the entity's $named permission"

            else -> null
        }
    }

    companion object {
        const val DELETE = "Delete"
        const val RESTORE = "Restore"
        const val PURGE = "Purge"

        fun of(args: Args): EntityOperations =
            EntityOperations(
                create = !args.flag("no-create"),
                update = !args.flag("no-update"),
                delete = args.flag("delete"),
                deletePermission = args.option("delete-permission") ?: DELETE,
                softDelete = args.flag("delete") && !args.flag("hard-delete"),
            )
    }
}

/** A module's manifest (hub module.schema.json), read, extended by `entity add` and written with two-space indents. */
internal object Manifests {
    private const val CONFLICT = 409
    private val mapper = JsonMapper.builder().build()
    private val nodes = JsonNodeFactory.instance

    fun empty(module: ModuleNames): ObjectNode =
        nodes
            .objectNode()
            .put("manifestVersion", "0.2")
            .put("name", module.kebab)
            .put("version", "1.0.0")
            .put("displayName", module.pascal)
            .put("description", "The ${module.pascal} module of ${module.app.name}.")
            .also {
                it.putArray("permissions")
                it.putArray("entities")
                it.putArray("operations")
            }

    fun read(path: Path): ObjectNode? = if (Files.isRegularFile(path)) mapper.readTree(Files.readString(path)) as? ObjectNode else null

    fun hasEntity(
        manifest: JsonNode,
        entity: String,
    ): Boolean = manifest["entities"]?.any { it["name"]?.asString() == entity } == true

    fun addEntity(
        manifest: ObjectNode,
        module: ModuleNames,
        entity: String,
        plural: String,
        route: ApiRoute,
        operations: EntityOperations = EntityOperations(),
        sensitive: List<String> = emptyList(),
        owned: String? = null,
    ) {
        val group = "${module.pascal}.$plural"
        val permissions = manifest.withArray("permissions")
        addOnce(permissions, "name", nodes.objectNode().put("name", group).put("displayName", plural))
        for (action in operations.permissions()) {
            addOnce(permissions, "name", nodes.objectNode().put("name", "$group.$action").put("parent", group))
        }
        if (owned != null) {
            addOnce(permissions, "name", nodes.objectNode().put("name", "$group.ReadAll").put("parent", group))
            addOnce(permissions, "name", nodes.objectNode().put("name", "$group.WriteAll").put("parent", group))
        }
        val declared = nodes.objectNode().put("name", entity)
        if (owned != null) {
            declared.put("tenancy", "tenantScoped")
            declared
                .putObject("recordAccess")
                .put("rule", owned)
                .put("readAll", "$group.ReadAll")
                .put("writeAll", "$group.WriteAll")
        }
        if (operations.softDelete) declared.put("softDelete", true)
        if (sensitive.isNotEmpty()) sensitive.forEach(declared.putArray("sensitiveProperties")::add)
        addOnce(manifest.withArray("entities"), "name", declared)
        val prefix = EntityNames.camel(module.kebab) + plural
        val path = route.collection
        val item = route.item
        val all =
            listOfNotNull(
                listOf("List", "GET", path, "Read"),
                listOf("Create", "POST", path, "Create").takeIf { operations.create },
                listOf("Get", "GET", item, "Read"),
                listOf("Update", "PATCH", item, "Update").takeIf { operations.update },
                listOf("Delete", "DELETE", item, operations.deletePermission).takeIf { operations.delete },
                listOf("Restore", "POST", "$item/actions/restore", EntityOperations.RESTORE).takeIf { operations.softDelete },
                listOf("Purge", "POST", "$item/actions/purge", EntityOperations.PURGE).takeIf { operations.softDelete },
            )
        for ((suffix, method, at, action) in all) {
            addOnce(
                manifest.withArray("operations"),
                "operationId",
                nodes
                    .objectNode()
                    .put("operationId", "$prefix$suffix")
                    .put("method", method)
                    .put("path", at)
                    .put("permission", "$group.$action")
                    .put("entity", entity),
            )
        }
    }

    /** A module error of status 409 (`errors` of the manifest), added once. */
    fun addError(
        manifest: ObjectNode,
        code: String,
        description: String,
    ) {
        addOnce(
            manifest.withArray("errors"),
            "code",
            nodes
                .objectNode()
                .put("code", code)
                .put("status", CONFLICT)
                .put("description", description),
        )
    }

    fun text(manifest: JsonNode): ByteArray = (mapper.writerWithDefaultPrettyPrinter().writeValueAsString(manifest) + "\n").toByteArray()

    private fun addOnce(
        array: ArrayNode,
        key: String,
        item: ObjectNode,
    ) {
        if (array.none { it[key]?.asString() == item[key].asString() }) array.add(item)
    }
}

/**
 * The 409 of an entity's natural key (hub spec/record-access.md rule R4: a repeated unique value is the same 409 whether
 * or not the caller sees the row that has it): the code `<Module>.<Plural>.<Field>Taken`, its manifest entry and its
 * texts in English and Czech (title and detail, which the web screens show).
 */
internal class KeyErrors(
    module: ModuleNames,
    entity: String,
    plural: String,
    key: EntityKey,
) {
    private val words = EntityNames.words(key.field.name).joinToString(" ")
    private val entityWords = EntityNames.words(entity).joinToString(" ")
    val code: String = codeOf(module, plural, key.field)
    val description: String = "A $entityWords with this $words exists in the tenant, whether or not the caller sees it."

    fun messages(): Map<String, Map<String, String>> =
        mapOf(
            "en" to
                mapOf(
                    "$code.Title" to "The $words is already used",
                    "$code.Detail" to "A $entityWords with this $words already exists.",
                ),
            "cs" to
                mapOf(
                    "$code.Title" to "Hodnota \u201e$words\u201c je již použita",
                    "$code.Detail" to "Záznam s touto hodnotou pole \u201e$words\u201c již existuje.",
                ),
        )

    companion object {
        /** The template values of the use case: the key's words and name (empty without a key). */
        fun values(
            module: ModuleNames,
            plural: String,
            key: EntityKey?,
        ): Map<String, String> =
            mapOf(
                "KeyField" to (key?.field?.name?.replaceFirstChar { it.uppercase(Locale.ROOT) } ?: ""),
                "KeyTakenCode" to (key?.let { codeOf(module, plural, it.field) } ?: ""),
                "keyWords" to (key?.let { EntityNames.words(it.field.name).joinToString(" ") } ?: ""),
                "keyName" to (key?.field?.name ?: ""),
            )

        private fun codeOf(
            module: ModuleNames,
            plural: String,
            field: EntityField,
        ) = "${module.pascal}.$plural.${field.name.replaceFirstChar { it.uppercase(Locale.ROOT) }}Taken"
    }
}

/**
 * The labels of the fixed values of an entity's fields, in the module's message catalogs (`en`, and `cs` with the English
 * words to translate): `<Module>.<Plural>.<Field>.<Value>`, added to what the catalogs already hold, with the manifest's
 * localization block that lists them.
 */
internal object ValueMessages {
    private val mapper = JsonMapper.builder().build()
    private val nodes = JsonNodeFactory.instance
    val CULTURES = listOf("en", "cs")

    fun add(
        plan: FilePlan,
        manifest: ObjectNode,
        module: ModuleNames,
        plural: String,
        fields: List<EntityField>,
        /** More messages by culture (an error's title and detail): added to what the catalogs hold, never over a text already there. */
        extra: Map<String, Map<String, String>> = emptyMap(),
    ) {
        if (fields.isEmpty() && extra.isEmpty()) return
        val localization = manifest["localization"] as? ObjectNode ?: manifest.putObject("localization").put("defaultCulture", "en")
        val resources = localization.withArray("resources")
        for (culture in CULTURES) {
            val resource = "i18n/$culture.json"
            if (resources.none { it.asString() == resource }) resources.add(resource)
            val path =
                module.app.root
                    .relativize(module.manifest.resolveSibling(resource))
                    .toString()
            val file = module.app.root.resolve(path)
            val messages =
                (if (Files.isRegularFile(file)) mapper.readTree(Files.readString(file)) as? ObjectNode else null) ?: nodes.objectNode()
            for (field in fields) {
                val name = field.name.replaceFirstChar { it.uppercase(Locale.ROOT) }
                for (value in field.values) {
                    val key = "${module.pascal}.$plural.$name.$value"
                    // A label already there may be translated: kept as it is.
                    if (!messages.has(key)) messages.put(key, label(value))
                }
            }
            extra[culture]?.forEach { (key, text) -> if (!messages.has(key)) messages.put(key, text) }
            plan.change(
                path,
                (mapper.writerWithDefaultPrettyPrinter().writeValueAsString(messages) + "\n").toByteArray(),
                "the labels of the values and the texts of the errors",
            )
        }
    }

    /** `InProgress` as words: `In progress`. */
    fun label(code: String): String = EntityNames.words(code).joinToString(" ").replaceFirstChar { it.uppercase(Locale.ROOT) }
}

/**
 * What the application's development seeds allow the generated API tests to check: another tenant's isolation (the second
 * tenant and its administrator) and a missing permission (the user with no role). `eolent new` writes them since
 * definition version 2; an older application's tests leave those checks out. A `single` application has one tenant, so
 * its tests never check isolation.
 */
internal object Isolation {
    private const val HINT =
        "the API test checks neither tenant isolation nor a missing permission: this application's DevTokens " +
            "(SECOND_TENANT, SECOND_ADMINISTRATOR, NO_ROLE_USER) and application-dev.properties (eolent.tenants.seed[1], " +
            "eolent.identity.seed[1] and [2]) do not both have the second tenant, its administrator and a user with no role " +
            "(add them together as eolent new writes them, then run entity add again for the test)"
    private const val SINGLE_HINT =
        "the API test does not check a missing permission: this application's DevTokens (NO_ROLE_USER) and " +
            "application-dev.properties (eolent.identity.seed[1]) do not have a user with no role " +
            "(add them together as eolent new writes them, then run entity add again for the test)"

    /** What to tell the developer when a test is left out for a seed that is missing; null when none is. */
    fun hint(
        app: Application,
        seeded: Seeded,
    ): String? =
        when {
            app.single -> SINGLE_HINT.takeIf { !seeded.noRole }
            else -> HINT.takeIf { !seeded.complete }
        }

    /** The template flags of the isolation and permission tests (see [seeded]). */
    fun flags(
        seeded: Seeded,
        operations: EntityOperations,
    ): Set<String> =
        buildSet {
            if (seeded.isolation) {
                add("Isolation")
                if (operations.update) add("IsolationUpdate")
                if (operations.delete) add("IsolationDelete")
                if (!operations.update && !operations.delete) add("IsolationNoIfMatch")
            }
            if (seeded.noRole) {
                add("NoRole")
                if (operations.create) add("NoRoleCreate")
            }
        }

    /** What the seeds allow the generated tests to check. */
    data class Seeded(
        val isolation: Boolean,
        val noRole: Boolean,
    ) {
        val complete: Boolean get() = isolation && noRole
    }

    /**
     * Each half, and that its parts agree: each constant the test signs in with (`DevTokens.SECOND_TENANT`,
     * `SECOND_ADMINISTRATOR`, `NO_ROLE_USER`) is the value of its development seed in `application-dev.properties`
     * (`eolent.tenants.seed[1].id`, `eolent.identity.seed[1].principal-id`, `eolent.identity.seed[2].principal-id`; in a
     * `single` application the user with no role is `eolent.identity.seed[1]` and there is no second tenant), and the
     * second administrator is seeded into `SECOND_TENANT` and the user with no role into `TENANT` (the `tenant-id` of those
     * two identity seeds; a `single` seed has none), so the principals the test signs in as exist, in the tenants it names.
     */
    fun seeded(app: Application): Seeded {
        val tokens = app.root.resolve("src/main/kotlin/${app.pkg.replace('.', '/')}/DevTokens.kt")
        val properties = app.root.resolve("src/main/resources/application-dev.properties")
        if (!Files.isRegularFile(tokens) || !Files.isRegularFile(properties)) return Seeded(isolation = false, noRole = false)
        val constants = Files.readString(tokens)
        val seeds = Files.readAllLines(properties).map { it.trim() }

        fun agrees(pairs: List<Pair<String, String>>): Boolean =
            pairs.all { (constant, key) ->
                val value = Regex("""const val $constant = "([^"]+)"""").find(constants)?.groupValues?.get(1)
                value != null && "$key=$value" in seeds
            }
        if (app.single) return Seeded(isolation = false, noRole = agrees(listOf("NO_ROLE_USER" to "eolent.identity.seed[1].principal-id")))
        return Seeded(
            // The second administrator must be an administrator: the other tenant's reads answer 404 only for someone who may read.
            isolation =
                "eolent.identity.seed[1].administrator=true" in seeds &&
                    agrees(
                        listOf(
                            "SECOND_TENANT" to "eolent.tenants.seed[1].id",
                            "SECOND_ADMINISTRATOR" to "eolent.identity.seed[1].principal-id",
                            "SECOND_TENANT" to "eolent.identity.seed[1].tenant-id",
                        ),
                    ),
            noRole =
                agrees(
                    listOf(
                        "NO_ROLE_USER" to "eolent.identity.seed[2].principal-id",
                        "TENANT" to "eolent.identity.seed[2].tenant-id",
                    ),
                ),
        )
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
