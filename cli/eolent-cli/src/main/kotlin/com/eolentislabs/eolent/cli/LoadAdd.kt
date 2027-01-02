package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/**
 * `eolent load add`: the load project of an application (hub spec/load.md) and its mapping, filled in from the
 * description of the old database (`eolent db import`) and from the definitions of the application's entities. What
 * cannot be filled in is a gap, listed in `load/gaps.md`. A file that exists is kept as it is.
 */
internal class LoadAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    private val mapper = JsonMapper.builder().build()
    private val steps = ArrayList<ReportStep>()
    private var failure: String? = null

    @Suppress("ReturnCount")
    fun run(): Report {
        val source = args.option("source") ?: "old"
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val problem =
            when {
                args.positional.size > WORDS -> "unexpected '${args.positional[WORDS]}'"
                !SOURCE_NAME.matches(source) -> "--source is a short name of the old system: lower case letters, digits and -"
                else -> null
            }
        if (problem != null) return Report(USAGE, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)
        return load(app, source)
    }

    @Suppress("ReturnCount")
    private fun load(
        app: Application,
        source: String,
    ): Report {
        val databases =
            try {
                databases(app)
            } catch (unreadable: IOException) {
                return failed(unreadable.message.orEmpty())
            } catch (unreadable: tools.jackson.core.JacksonException) {
                return failed("a description of the old database is not the JSON expected: ${unreadable.originalMessage}")
            } catch (unreadable: IllegalArgumentException) {
                return failed("a description of the old database cannot be read: ${unreadable.message}")
            }
        if (databases.first.isEmpty()) {
            return failed(
                "there is no description of the old database: run `eolent db import --module <Name> --describe <names.json>` " +
                    "first (it writes import/<Name>.import.json), or give --describe <names.json>.",
            )
        }
        val (entities, unreadable) = LoadEntities(app).read()
        if (entities.isEmpty()) return failed(noEntity(unreadable))
        val drafted = LoadDrafting(source, entities, unreadable, databases.second).draft(databases.first)
        val draft = drafted.copy(gaps = databases.third + drafted.gaps)
        // Tables whose names say no entity of the application: a person says which is which, in a file proposed to them.
        // A proposal that the person removed is not made again.
        val proposal =
            namesProposal(databases.first, entities).takeIf {
                args.option("describe") == null && !databases.second &&
                    (Files.exists(app.root.resolve(NAMES)) || NAMES_PROPOSED !in recorded(app.root))
            }
        if (draft.writers.isEmpty() && proposal != null) {
            // Nothing but the file to fill in: no table has the name of an entity, so there is nothing to load yet.
            keep(app.root, NAMES, proposal)
            noteProposed(app.root, args.dryRun)?.let(steps::add)
            return answer(args.dryRun, steps, draft.gaps, FILL_IN)
        }
        if (draft.writers.isEmpty()) {
            return failed(
                "no table of the description matches an entity of the application: name the entities in the description file " +
                    "(--describe). " + draft.gaps.take(SHOWN).joinToString(" "),
            )
        }
        write(app, draft)
        // After a step that failed nothing is written, and there is nothing to fill in yet.
        if (failure == null) {
            proposal?.let {
                keep(app.root, NAMES, it)
                noteProposed(app.root, args.dryRun)?.let(steps::add)
            }
        }
        val again = unreadable.filter { "without a loading operation" in it.reason }.map { "${it.module}.${it.entity}: ${it.reason}" }
        return report(draft.gaps, databases.third + again, partly = proposal != null)
    }

    // The reports of `eolent db import`, or the description file alone; true when only names are known. The last are the
    // names of a names file that the reports do not have.
    private fun databases(app: Application): Triple<List<OldDatabase>, Boolean, List<String>> {
        val folder = app.root.resolve("import")
        val reports =
            if (Files.isDirectory(folder)) {
                Files.list(folder).use { files ->
                    files.filter { it.fileName.toString().endsWith(".import.json") }.sorted().toList()
                }
            } else {
                emptyList()
            }
        val names = args.option("describe")?.let { mapper.readTree(Files.readString(workingDirectory.resolve(it))) }
        return if (reports.isNotEmpty()) {
            val read = reports.map { OldDatabase.ofReport(mapper.readTree(Files.readString(it))) }
            val named = names?.let { said -> read.map { OldDatabase.named(it, said) } } ?: read
            Triple(named, false, names?.let { unmatchedNames(read, it) }.orEmpty())
        } else {
            // With a description file alone, every name in it is a table of the old database.
            Triple(listOfNotNull(names?.let(OldDatabase::ofDescription)), true, emptyList())
        }
    }

    private fun noEntity(unreadable: List<Unreadable>): String =
        if (unreadable.isEmpty()) {
            "the application's modules have no entity definition: add the entities first (`eolent module add`, `eolent entity add`)."
        } else {
            "no entity of the application's modules can be loaded: ${unreadable.joinToString("; ") { it.reason }}."
        }

    private fun write(
        app: Application,
        draft: LoadDraft,
    ) {
        // Both files that are changed are checked before anything is written.
        val settings = edit(app.root, SETTINGS, "the load project in the build") { LoadProject.settings(it) }
        val catalog = edit(app.root, CATALOG, "the library of the load program") { LoadProject.catalog(it) }
        if (failure != null) return
        val files = LoadProject(app, draft.writers)
        files.files().forEach { (path, text) -> keep(app.root, path, text) }
        keep(app.root, "load/mapping.json", draft.mapping)
        keep(app.root, "load/gaps.md", gapsFile(draft.gaps))
        listOfNotNull(settings, catalog).forEach { it() }
        ignore(app.root)
        key(app.root)
    }

    // A file the person has not got yet; one that exists is theirs.
    private fun keep(
        root: Path,
        path: String,
        text: String,
    ) {
        val file = root.resolve(path)
        if (Files.exists(file)) {
            steps += ReportStep("edit", path, "skipped", "exists: kept as it is")
            return
        }
        if (!args.dryRun) {
            Files.createDirectories(file.parent)
            Files.writeString(file, text)
        }
        steps += ReportStep("edit", path, done(args.dryRun))
    }

    // Answers what writes the change; the check is made at once.
    private fun edit(
        root: Path,
        path: String,
        why: String,
        change: (String) -> String?,
    ): (() -> Unit)? {
        val file = root.resolve(path)
        val changed = if (Files.isRegularFile(file)) change(Files.readString(file)) else null
        if (changed == null) {
            failure = "$path is missing, or has not the lines `eolent new` wrote: add the load project to it by hand."
            steps += ReportStep("edit", path, "failed", "nothing was written")
            return null
        }
        val same = changed == Files.readString(file)
        return {
            if (!same && !args.dryRun) Files.writeString(file, changed)
            steps += ReportStep("edit", path, if (same) "skipped" else done(args.dryRun), why)
        }
    }

    private fun ignore(root: Path) {
        val path = ".gitignore"
        val file = root.resolve(path)
        if (!Files.exists(file)) return keep(root, path, IGNORE_LINES)
        val text = Files.readString(file)
        val there = "load/load-key.env" in text
        if (!there && !args.dryRun) Files.writeString(file, text.trimEnd('\n') + "\n\n" + IGNORE_LINES)
        steps +=
            ReportStep(
                "edit",
                path,
                if (there) "skipped" else done(args.dryRun),
                "keeps the files of a load that hold personal data or the key out of version control",
            )
    }

    // The key is made once, in a file only its owner reads; it is never printed.
    private fun key(root: Path) {
        val path = "load/load-key.env"
        val file = root.resolve(path)
        if (Files.exists(file)) {
            steps += ReportStep("edit", path, "skipped", "exists: the load key is made once")
            return
        }
        if (!args.dryRun) {
            Files.createDirectories(file.parent)
            if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
                Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))
            }
            val key = ByteArray(KEY_BYTES).also(SecureRandom()::nextBytes)
            Files.writeString(file, "EOLENT_LOAD_KEY=${Base64.getEncoder().encodeToString(key)}\n")
        }
        steps += ReportStep("edit", path, done(args.dryRun), "a new load key")
    }

    private fun report(
        gaps: List<String>,
        unused: List<String>,
        partly: Boolean,
    ): Report {
        failure?.let { return failed(it) }
        val named =
            "Some tables have names of no entity: fill each \"?\" in $NAMES, delete load/mapping.json if you have not " +
                "changed it, and run `eolent load add --describe $NAMES`"
        val next =
            // Said here too: a gaps.md that exists is kept, and the text answer does not list the gaps.
            unused +
                listOfNotNull(
                    named.takeIf { partly },
                    "Read load/gaps.md (${gaps.size}) and finish load/mapping.json and its checks",
                    "Set the variables: DB_URL, DB_USER, DB_PASSWORD (the application's database, started as the application is), " +
                        "EOLENT_LOAD_SOURCE (the old one, a user that only reads), and for a run " +
                        "`set -a; . load/load-key.env; set +a` (keep a copy of the key outside the repository)",
                    "Then `eolent load plan`",
                )
        return answer(args.dryRun, steps, gaps, next)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = steps, error = problem)

    private companion object {
        const val COMMAND = "load add"
        const val USAGE = "usage"

        /** `load`, `add`. */
        const val WORDS = 2
        const val SHOWN = 5
        const val KEY_BYTES = 32
        const val SETTINGS = "settings.gradle.kts"
        const val CATALOG = "gradle/libs.versions.toml"
        const val IGNORE_LINES =
            "# A load (spec/load.md): personal data and the key of the load.\n" +
                "load/users.csv\nload/merge.csv\nload/report/\nload/load-key.env\n"
        val SOURCE_NAME = Regex("^[a-z][a-z0-9-]{0,30}$")
    }
}

private fun recorded(root: Path): List<String> {
    val file = root.resolve(RECORD)
    if (!Files.exists(file)) return emptyList()
    return Files.readAllLines(file).filter { it.isNotEmpty() && !it.startsWith("#") }
}

// Notes that the names file was proposed, so that one the person removes stays removed.
private fun noteProposed(
    root: Path,
    dryRun: Boolean,
): ReportStep? {
    val lines = recorded(root)
    if (NAMES_PROPOSED in lines) return null
    val file = root.resolve(RECORD)
    if (!dryRun) {
        Files.createDirectories(file.parent)
        Files.writeString(file, RECORD_HEAD + (lines + NAMES_PROPOSED).sorted().joinToString("") { "$it\n" })
    }
    return ReportStep("edit", RECORD, done(dryRun), "what the load project got")
}

private fun done(dryRun: Boolean): String = if (dryRun) "planned" else "done"

private fun answer(
    dryRun: Boolean,
    steps: List<ReportStep>,
    gaps: List<String>,
    next: List<String>,
): Report {
    val data = gaps.mapIndexed { i, gap -> "gap${i + 1}" to gap }.toMap()
    return Report(
        "load add",
        ok = true,
        dryRun = dryRun,
        steps = steps,
        error = null,
        next = next,
        data = data.takeIf { it.isNotEmpty() },
    )
}

private const val NAMES = "load/names.json"
private const val RECORD = "load/added.txt"
private const val NAMES_PROPOSED = "names file"
private const val RECORD_HEAD =
    "# What `eolent load add` has put into the load project and listed in gaps.md. A line here is not added again: " +
        "delete it to have it added.\n"

private val FILL_IN =
    listOf(
        "No table has the name of an entity of the application, so nothing else is written: in $NAMES fill each " +
            "\"?\" with your entity and its field (what stays \"?\" is not loaded)",
        "Then `eolent load add --describe $NAMES`",
    )

private fun gapsFile(gaps: List<String>): String =
    "# What `eolent load add` could not fill in\n\n" +
        (if (gaps.isEmpty()) "Nothing.\n" else gaps.joinToString("") { "- $it\n" })

/** The entities the load can write, read from the definitions of the application's modules and their use cases. */
internal class LoadEntities(
    private val app: Application,
) {
    private val mapper = JsonMapper.builder().build()
    private val found = ArrayList<LoadEntity>()
    private val unreadable = ArrayList<Unreadable>()

    fun read(): Pair<List<LoadEntity>, List<Unreadable>> {
        val modules = app.root.resolve("modules")
        if (Files.isDirectory(modules)) {
            Files.list(modules).use { it.sorted().toList() }.forEach(::module)
        }
        return found to unreadable
    }

    private companion object {
        /** A create that takes a body: a record with lines has its parameters on lines of their own. */
        val CREATE = Regex("""fun create\(\s*body\b""")
        val PROPERTY = Regex("""^val (\w+): (\w+)(\??)(?: = [^,]+)?,?$""")

        /** The types of the properties of the request of a line's load, as a definition names them. */
        val LINE_TYPES =
            mapOf(
                "String" to "string",
                "Int" to "int",
                "Long" to "long",
                "BigDecimal" to "decimal",
                "Boolean" to "bool",
                "LocalDate" to "date",
                "Instant" to "datetime",
                "UUID" to "guid",
                "JsonField" to "json",
            )
    }

    // Lines have no definition of their own: the manifest names them, and their loading operation says what they take.
    private fun lines(folder: Path) {
        // The folder has the name in kebab case; the mapping names a module in PascalCase, as the definitions do.
        val pascal =
            folder.fileName
                .toString()
                .split('-')
                .joinToString("") { word -> word.replaceFirstChar { it.uppercase(Locale.ROOT) } }
        val module = ModuleNames(pascal, app)
        val manifest = runCatching { mapper.readTree(Files.readString(module.manifest)) }.getOrNull() ?: return
        val moduleName = manifest["name"]?.asString() ?: module.kebab
        manifest["entities"]
            ?.toList()
            .orEmpty()
            .mapNotNull { entity ->
                val parent = entity["linesOf"]?.asString()?.substringAfterLast('.')
                val name = entity["name"]?.asString()
                if (parent == null || name == null) null else name to parent
            }.forEach { (name, parent) -> line(module, moduleName, name, parent) }
    }

    @Suppress("ReturnCount")
    private fun line(
        module: ModuleNames,
        manifest: String,
        name: String,
        parent: String,
    ) {
        fun refuse(reason: String) {
            unreadable += Unreadable(module.kebab, name, reason)
        }
        val loading =
            source(module, "application", "${name}Loading.kt")
                ?: return refuse(
                    "its lines were generated without a loading operation: run `eolent entity add $name --module " +
                        "${module.pascal} --lines-of $parent` again, with the --field and --total of the first time, " +
                        "and then this command",
                )
        val fields = lineFields(name, loading) ?: return refuse("the class ${name}Load of ${name}Loading.kt could not be read")
        if (source(module, "infrastructure", "Jpa${parent}Store.kt") == null ||
            source(module, "infrastructure", "Jpa${name}Store.kt")?.contains("class ${name}Row(") != true
        ) {
            return refuse("there is no class ${name}Row in Jpa${name}Store.kt")
        }
        found +=
            LoadEntity(
                module,
                manifest,
                name,
                name,
                fields,
                validates = true,
                updates = true,
                deletes = false,
                lineOf = parent,
            )
    }

    // The properties of the request of the load, each with what the comments above it say.
    @Suppress("ReturnCount")
    private fun lineFields(
        name: String,
        loading: String,
    ): List<LoadField>? {
        val text = loading.replace("\r\n", "\n")
        val declared = text.substringAfter("data class ${name}Load(\n", "").substringBefore("\n)")
        var reference: String? = null
        var values = emptyList<String>()
        val fields = ArrayList<LoadField>()
        for (line in declared.lines().map(String::trim).filter(String::isNotEmpty)) {
            val property = PROPERTY.find(line)
            when {
                line.startsWith("// ref ") -> {
                    reference = line.removePrefix("// ref ").trim()
                }

                line.startsWith("// one of ") -> {
                    values = line.removePrefix("// one of ").trim().split('|')
                }

                property != null -> {
                    val (field, kotlin, nullable) = property.destructured
                    val type = LINE_TYPES[kotlin] ?: return null
                    fields += LoadField(field, type, nullable.isEmpty(), defaulted = false, reference, values)
                    reference = null
                    values = emptyList()
                }

                !line.startsWith("//") && !line.startsWith("/*") && !line.startsWith("*") -> {
                    return null
                }
            }
        }
        return fields.takeIf { it.isNotEmpty() }
    }

    private fun module(folder: Path) {
        lines(folder)
        val definitions = folder.resolve("entities")
        if (!Files.isDirectory(definitions)) return
        Files
            .list(definitions)
            .use { files ->
                files.filter { it.fileName.toString().endsWith(".json") }.sorted().toList()
            }.forEach { entity(folder.fileName.toString(), it) }
    }

    @Suppress("ReturnCount")
    private fun entity(
        folder: String,
        file: Path,
    ) {
        val name = file.fileName.toString().removeSuffix(".json")

        fun refuse(reason: String) {
            unreadable += Unreadable(folder, name, reason)
        }
        val definition =
            runCatching { mapper.readTree(Files.readString(file)) }.getOrNull()
                ?: return refuse("the definition of $name is not JSON")
        val module = definition["module"]?.asString() ?: return refuse("the definition of $name names no module")
        val plural = definition["plural"]?.asString() ?: return refuse("the definition of $name names no plural")
        val fields = fields(definition) ?: return refuse("the fields of the definition of $name could not be read")
        val names = ModuleNames(module, app)
        val useCase = source(names, "application", "$plural.kt")
        if (useCase == null || !CREATE.containsMatchIn(useCase)) {
            return refuse("there is no create in $plural.kt beside the definition of $name")
        }
        if (source(names, "infrastructure", "Jpa${name}Store.kt")?.contains("class ${name}Row(") != true) {
            return refuse("there is no class ${name}Row in Jpa${name}Store.kt")
        }
        val manifest =
            runCatching { mapper.readTree(Files.readString(names.manifest))["name"]?.asString() }.getOrNull() ?: names.kebab
        val totals =
            definition["lines"]
                ?.get("totals")
                ?.toList()
                .orEmpty()
                .mapNotNull { it["name"]?.asString() }
        found +=
            LoadEntity(
                names,
                manifest,
                name,
                plural,
                fields,
                validates = "fun validateCreate(" in useCase,
                updates = "fun update(" in useCase,
                deletes = "fun delete(" in useCase,
                totals = totals,
            )
    }

    private fun fields(definition: JsonNode): List<LoadField>? {
        val fields = definition["fields"] ?: return null
        return (0 until fields.size()).map { index ->
            val field = fields[index]
            val name = field["name"]?.asString() ?: return null
            val type = field["type"]?.asString()?.takeIf { it in LoadProject.TYPES } ?: return null
            val defaulted = field["default"] != null
            val required = field["required"]?.asBoolean() == true && !defaulted
            val values = field["values"]?.let { all -> (0 until all.size()).map { all[it].asString() } }.orEmpty()
            LoadField(name, type, required, defaulted, field["reference"]?.asString(), values)
        }
    }

    private fun source(
        module: ModuleNames,
        layer: String,
        file: String,
    ): String? {
        val path =
            app.root.resolve(
                "modules/${module.kebab}/${module.kebab}-$layer/src/main/kotlin/${module.pkg.replace('.', '/')}/$layer/$file",
            )
        return if (Files.isRegularFile(path)) Files.readString(path) else null
    }
}
