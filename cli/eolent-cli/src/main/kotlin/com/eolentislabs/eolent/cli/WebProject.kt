package com.eolentislabs.eolent.cli

import com.eolentislabs.eolent.cli.db.Naming
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.TimeUnit

private fun putFields(
    definition: ObjectNode,
    fields: List<EntityField>,
    key: String?,
) {
    val array = definition.putArray("fields")
    for (field in fields) {
        val node =
            array
                .addObject()
                .put("name", field.name)
                .put("type", field.type.name.lowercase(Locale.ROOT))
                .put("required", field.required)
        if (field.type == FieldType.STRING || field.type == FieldType.JSON) node.put("length", field.length)
        putNumberFormat(node, field, key)
        if (field.long) node.put("long", true)
        if (field.numbered) node.put("readOnly", true)
        // `reference` only marks the field: the screens take the target, an add-on's with its `module`, from
        // `references` by the field's name, and refuse a definition that has one without the other.
        (field.reference ?: field.addOn?.let { AddOnReference.KNOWN.getValue(it).entity })?.let { node.put("reference", it) }
        if (field.values.isNotEmpty()) {
            val values = node.putArray("values")
            field.values.forEach { values.add(it) }
        }
        field.default?.let { node.put("default", it) }
    }
}

// The places of an amount, so that the screens write 879.00, and no grouping for a number people use: 1238, not 1,238.
private fun putNumberFormat(
    node: ObjectNode,
    field: EntityField,
    key: String?,
) {
    if (field.type == FieldType.DECIMAL) node.put("scale", field.scale)
    if ((field.type == FieldType.INT || field.type == FieldType.LONG) && field.name == key) node.put("grouping", false)
}

// The groups of the screens, in the order their first fields come in; titles that differ only in case are one group.
private fun putGroups(
    definition: ObjectNode,
    fields: List<EntityField>,
) {
    val groups = fields.filter { it.group != null }.groupBy { groupName(it.group!!).lowercase(Locale.ROOT) }
    if (groups.isEmpty()) return
    val array = definition.putArray("groups")
    for (members in groups.values) {
        val title = members.first().group!!
        val group = array.addObject().put("name", groupName(title))
        group.putObject("title").put("en", title)
        val names = group.putArray("fields")
        members.forEach { names.add(it.name) }
    }
}

// The screens then offer Undo, the Deleted view, Restore and Purge instead of saying that the record is gone for good.
private fun putSoftDelete(
    definition: ObjectNode,
    operations: EntityOperations,
) {
    if (operations.softDelete) definition.put("softDelete", true)
}

/**
 * The entity definition of an entity (definition.schema.json of `@eolent/web`): what the web project's screens need to
 * know about it, with the API path, the id parameter and the operation ids as this stack serves them. `entity add`
 * writes it to `modules/<module>/entities/<Entity>.json` for every entity, so a later `--ui` of an entity that refers to
 * it finds the names of its picker.
 */
internal object EntityDefinitions {
    private val mapper = JsonMapper.builder().build()
    private val nodes = JsonNodeFactory.instance

    fun path(
        module: ModuleNames,
        entity: String,
    ): String = "modules/${module.kebab}/entities/$entity.json"

    /**
     * The definition, or the problem when a field refers to an entity whose definition is missing and [strict] (`--ui`,
     * whose picker needs the target's names). Without --ui a missing target (an entity made before definitions existed)
     * is described from the manifest (its list's path) and the default naming field `name`, and [guessed] names it.
     */
    fun of(
        module: ModuleNames,
        manifest: JsonNode,
        entity: String,
        plural: String,
        code: EntityCode,
        fields: List<EntityField>,
        operations: EntityOperations,
        strict: Boolean,
        guessed: MutableList<String>,
    ): Pair<ObjectNode?, String?> {
        val references = nodes.objectNode()
        for (field in fields.filter { it.reference != null }) {
            val target = field.reference!!
            val (apiPath, display, targetPlural) =
                if (target == entity) {
                    Triple(code.route.path, code.name.wire, plural)
                } else {
                    other(module, manifest, target, strict, guessed) ?: return null to missing(module, target)
                }
            val reference =
                nodes
                    .objectNode()
                    .put("entity", target)
                    .put("apiPath", apiPath)
                    .put("idParam", ApiRoute.of(manifest, target, targetPlural).idParam)
                    .put("display", display)
                    .put("plural", targetPlural)
            // A reference to a lookup is a select of all its rows, ordered by sortOrder.
            if (target != entity && DefinitionReader.isLookup(module, target)) reference.put("lookup", true)
            references.set(field.name, reference)
        }
        val definition =
            nodes
                .objectNode()
                .put("definitionVersion", VERSION)
                .put("module", module.pascal)
                .put("entity", entity)
                .put("plural", plural)
                .put("apiPath", code.route.path)
                .put("idParam", code.route.idParam)
                .put("operationPrefix", EntityNames.camel(module.kebab) + plural)
        code.name.declareIn(definition)
        // A server field is left out: the definition (version 2) has no read-only field yet, and the screens would put it
        // into the create and edit forms. The API still answers it.
        // The owner's property (--owned) is left out too: the definition's `owner` block below says it, and the screens take
        // it from there.
        val written = fields.filter { (!it.server || it.numbered) && !it.owner }
        putFields(definition, written, code.key?.field?.name)
        putGroups(definition, written)
        code.owned?.let { putOwner(definition, it) }
        definition
            .put("create", operations.create)
            .put("update", operations.update)
            .put("delete", operations.delete)
            .put("deletePermission", operations.deletePermission)
        putSoftDelete(definition, operations)
        for (field in written) {
            field.addOn?.let { AddOnReference.KNOWN.getValue(it).describe(references.putObject(field.name)) }
        }
        definition.set("references", references)
        // The list takes `q`: its screen has a search box, and a picker reads the pages of a search.
        definition.put("search", true)
        return definition to null
    }

    // The owner block of --owned: the rule and the last parts of the entity's ReadAll and WriteAll permissions.
    private fun putOwner(
        definition: ObjectNode,
        rule: String,
    ) {
        definition
            .putObject("owner")
            .put("rule", rule)
            .put("readAllPermission", "ReadAll")
            .put("writeAllPermission", "WriteAll")
    }

    // Another entity's list path, naming field and plural: from its definition, else (without strict) from the manifest
    // and the default naming field; null when strict and the definition is missing.
    private fun other(
        module: ModuleNames,
        manifest: JsonNode,
        target: String,
        strict: Boolean,
        guessed: MutableList<String>,
    ): Triple<String, String, String>? {
        val file = module.app.root.resolve(path(module, target))
        val other = runCatching { mapper.readTree(Files.readString(file)) }.getOrNull()
        return when {
            other != null -> {
                Triple(other["apiPath"].asString(), displayOf(other), other["plural"].asString())
            }

            strict -> {
                null
            }

            else -> {
                val targetPlural = pluralOf(manifest, target)
                guessed += target
                Triple(ApiRoute.of(manifest, target, targetPlural).path, "name", targetPlural)
            }
        }
    }

    // The plural of an entity, from the permission of its List operation in the manifest (<Module>.<Plural>.Read).
    fun pluralOf(
        manifest: JsonNode,
        target: String,
    ): String =
        manifest["operations"]
            ?.firstOrNull { it["entity"]?.asString() == target && it["operationId"]?.asString().orEmpty().endsWith("List") }
            ?.get("permission")
            ?.asString()
            ?.split('.')
            ?.getOrNull(1) ?: Naming.plural(target)

    private fun missing(
        module: ModuleNames,
        target: String,
    ): String =
        "${path(module, target)} is missing: the entity $target has no definition for the web project's picker " +
            "(entity add of this version writes it; write it by hand from definition.schema.json of @eolent/web)"

    fun text(definition: JsonNode): ByteArray =
        (mapper.writerWithDefaultPrettyPrinter().writeValueAsString(definition) + "\n").toByteArray()

    // The field that names a row, as the definition's reader picks it: its `display` when it has one (an entity without a
    // text field), else the first required text field, else the first text field; a field of values only when there is no
    // other.
    private fun displayOf(definition: JsonNode): String {
        definition["display"]?.let { return it.asString() }
        val strings = definition["fields"].filter { it["type"].asString() == "string" && it["long"]?.asBoolean() != true }
        val texts = strings.filter { it["values"] == null }.ifEmpty { strings }
        return (texts.firstOrNull { it["required"].asBoolean() } ?: texts.first())["name"].asString()
    }

    /** The definition version written: 2 (values and a default on a field, the plural of a reference's target). */
    const val VERSION = 2
}

/** A program the command line runs: its exit code and what it wrote on stdout and stderr. */
internal data class ToolResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/** Runs a program in a folder; the tests replace it. */
internal fun interface ToolRunner {
    fun run(
        command: List<String>,
        folder: Path,
    ): ToolResult

    /** A program that takes as long as it takes, such as a load: it is not stopped after a time. */
    fun unlimited(
        command: List<String>,
        folder: Path,
    ): ToolResult = run(command, folder)
}

internal object ProcessRunner : ToolRunner {
    private const val TIMEOUT_MINUTES = 15L

    // A grandchild that keeps a stream open after the program ends does not hold the command.
    private const val READER_SECONDS = 10L

    override fun run(
        command: List<String>,
        folder: Path,
    ): ToolResult = start(command, folder, TIMEOUT_MINUTES)

    override fun unlimited(
        command: List<String>,
        folder: Path,
    ): ToolResult = start(command, folder, Long.MAX_VALUE)

    private fun start(
        command: List<String>,
        folder: Path,
        minutes: Long,
    ): ToolResult {
        val process =
            runCatching {
                // Every program started here gets this JDK as JAVA_HOME (node and npx ignore it). ./gradlew runs on this
                // command line's JDK 25 whatever JDK the PATH or JAVA_HOME of the shell names, and Gradle then uses it as
                // the toolchain too, also where its detection cannot see it (Homebrew's keg-only openjdk@25).
                ProcessBuilder(command)
                    .directory(folder.toFile())
                    .also { it.environment()["JAVA_HOME"] = System.getProperty("java.home") }
                    .start()
            }.getOrElse { return ToolResult(-1, "", "${command.first()} could not be started: ${it.message}") }
        process.outputStream.close()
        // Both streams are read while the program runs, so a full pipe never blocks it.
        // Both streams are read on threads, so the timeout below covers a program that hangs with its streams open; the
        // buffers are synchronized because a reader may still append after its join gives up.
        val stdout = StringBuffer()
        val stderr = StringBuffer()
        val readers =
            listOf(
                Thread.ofVirtual().start { stdout.append(process.inputStream.bufferedReader().readText()) },
                Thread.ofVirtual().start { stderr.append(process.errorStream.bufferedReader().readText()) },
            )
        if (!process.waitFor(minutes, TimeUnit.MINUTES)) {
            process.descendants().forEach { it.destroyForcibly() }
            process.destroyForcibly()
            readers.forEach { it.join(Duration.ofSeconds(READER_SECONDS)) }
            // What the program wrote before it was stopped stays in the result, so its last lines can be reported.
            return ToolResult(-1, stdout.toString(), "$stderr\n${command.first()} did not finish in $TIMEOUT_MINUTES minutes")
        }
        readers.forEach { it.join(Duration.ofSeconds(READER_SECONDS)) }
        return ToolResult(process.exitValue(), stdout.toString(), stderr.toString())
    }
}

/**
 * `@eolent/web`, the web project tooling every stack shares (eolent-react), run through npx: Node.js 22.18 or newer is
 * the one thing the web project needs besides the JDK. EOLENT_WEB_PACKAGE replaces the package (a path to a packed
 * `@eolent/web` tarball, or another version), for a release that is not on npm yet.
 */
@Suppress("TooManyFunctions") // One function per command of the tool.
internal class WebTool(
    private val runner: ToolRunner,
    private val environment: Map<String, String> = System.getenv(),
) {
    /** The check of a new entity's path against the modules of the application at [root] ([ServedPaths]). */
    fun servedPaths(root: Path): ServedPaths = ServedPaths(root, runner, environment)

    private val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")

    /** The version of the @eolent packages (eolent-react) a web project of this release uses. */
    val kitVersion: String get() = CliApp.buildVersions["eolentReact"] ?: "unknown"

    val packageSpec: String
        get() = environment["EOLENT_WEB_PACKAGE"]?.takeIf { it.isNotBlank() } ?: "@eolent/web@${CliApp.buildVersions["eolentWeb"]}"

    /**
     * Why this release cannot write a web project behind a proxy: its @eolent/web is older than [FIRST_PROXY_WEB], the first
     * with the proxy variant, and EOLENT_WEB_PACKAGE names no other. Null when it can. Asked before anything is written.
     */
    fun proxyProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? {
        if (!environment["EOLENT_WEB_PACKAGE"].isNullOrBlank()) return null
        if (version == null) return null
        if (!isOlder(version, FIRST_PROXY_WEB)) return null
        return "--auth proxy needs @eolent/web $FIRST_PROXY_WEB or later, and this command line runs $version: use the " +
            "eolent of a later release, or set EOLENT_WEB_PACKAGE to an @eolent/web package that has it"
    }

    /** Why this release cannot add the button of a collection action (its @eolent/web is too old); null when it can. */
    fun collectionActionProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? {
        if (!environment["EOLENT_WEB_PACKAGE"].isNullOrBlank() || version == null ||
            !isOlder(version, FIRST_COLLECTION_ACTION_WEB)
        ) {
            return null
        }
        return "the button needs @eolent/web $FIRST_COLLECTION_ACTION_WEB or later and this release has $version: " +
            "leave out --ui, or set EOLENT_WEB_PACKAGE to an @eolent/web package that has it"
    }

    /** Why this release cannot put the import button into written screens (its @eolent/web is too old); null when it can. */
    fun importButtonProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? {
        if (!environment["EOLENT_WEB_PACKAGE"].isNullOrBlank() || version == null) return null
        if (!isOlder(version, FIRST_IMPORT_SCREENS_WEB)) return null
        return "@eolent/web $version cannot add it: use the eolent of a release with @eolent/web $FIRST_IMPORT_SCREENS_WEB or " +
            "later, or set EOLENT_WEB_PACKAGE to an @eolent/web package that has it"
    }

    /**
     * Why the screens of [fields] cannot be written with this release's @eolent/web: an older one knows no long text and no
     * groups, would give the list a column of the whole text and put the fields of a group among the others. Null when it can.
     */
    fun fieldsProblem(
        fields: List<EntityField>,
        version: String? = CliApp.buildVersions["eolentWeb"],
    ): String? {
        jsonProblem(fields, version)?.let { return it }
        val long = fields.firstOrNull { it.long }
        val what =
            when {
                long != null -> "${long.name} is a long text, and the screens of @eolent/web $version would give the list a column of it"
                fields.any { it.numbered } -> "--number is shown read-only, which the screens of @eolent/web $version do not do"
                fields.any { it.group != null } -> "group= puts fields into sections of the form, which @eolent/web $version does not do"
                else -> return null
            }
        if (canUse(FIRST_LONG_TEXT_WEB, version)) return null
        return "$what: the screens need $FIRST_LONG_TEXT_WEB or later. Leave out --ui, use the eolent of a later release, or set " +
            "EOLENT_WEB_PACKAGE to an @eolent/web package that has it"
    }

    // An @eolent/web that does not know the type json refuses the definition.
    private fun jsonProblem(
        fields: List<EntityField>,
        version: String?,
    ): String? {
        val json = fields.firstOrNull { it.type == FieldType.JSON } ?: return null
        if (canUse(FIRST_JSON_WEB, version)) return null
        return "${json.name} is a JSON field, and the screens of @eolent/web $version cannot show it: the screens need " +
            "$FIRST_JSON_WEB or later. Leave out --ui, use the eolent of a later release, or set EOLENT_WEB_PACKAGE to an " +
            "@eolent/web package that has it"
    }

    /** What to say of a written definition with a JSON field that this release's @eolent/web cannot read; null when it can. */
    fun jsonNote(
        entity: String,
        fields: List<EntityField>,
        version: String? = CliApp.buildVersions["eolentWeb"],
    ): String? {
        if (fields.none { it.type == FieldType.JSON && !it.server } || canUse(FIRST_JSON_WEB, version)) return null
        return "the definition of $entity has a field of the type json, which @eolent/web $version does not know: it writes no " +
            "screens of $entity (and leaves its section off other records) until the application is on $FIRST_JSON_WEB or later"
    }

    /** Why screens cannot show the records of add-ons that [fields] name, or null when they can. */
    fun addOnProblem(
        fields: List<EntityField>,
        version: String? = CliApp.buildVersions["eolentWeb"],
    ): String? =
        if (fields.none { it.addOn != null } || canUse(AddOnReference.FIRST_WEB, version)) {
            null
        } else {
            "--ui cannot show an add-on's record by its name with @eolent/web $version: that needs " +
                "${AddOnReference.FIRST_WEB} or later. Leave out --ui, or set EOLENT_WEB_PACKAGE to a package that has it"
        }

    /** Whether the @eolent/web this release runs has `soft-delete`, which brings written screens to the soft delete. */
    fun canConvertScreens(version: String? = CliApp.buildVersions["eolentWeb"]): Boolean = canUse(FIRST_SOFT_DELETE_SCREENS_WEB, version)

    private fun canUse(
        first: String,
        version: String?,
    ): Boolean = !environment["EOLENT_WEB_PACKAGE"].isNullOrBlank() || version == null || !isOlder(version, first)

    /** Why a definition cannot say that an entity has a history with this release's @eolent/web, or null when it can. */
    fun historyProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? =
        if (canUse(FIRST_HISTORY_WEB, version)) {
            null
        } else {
            "the definition for the web project does not say history, because @eolent/web $version cannot show one: the " +
                "screens need $FIRST_HISTORY_WEB or later"
        }

    /** Why a definition cannot say that the rows of an entity's list can be chosen with this release's @eolent/web, or null. */
    fun bulkProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? =
        if (canUse(FIRST_BULK_WEB, version)) {
            null
        } else {
            "the definition for the web project does not say bulk, because @eolent/web $version cannot choose rows: the " +
                "screens need $FIRST_BULK_WEB or later"
        }

    /** Why the screens of a record with lines cannot be written with this release's @eolent/web, or null when they can. */
    fun linesProblem(version: String? = CliApp.buildVersions["eolentWeb"]): String? =
        if (canUse(FIRST_LINES_WEB, version)) {
            null
        } else {
            "--ui of lines writes the record's screens with its lines, and the screens of @eolent/web $version would leave them " +
                "out: they need $FIRST_LINES_WEB or later. Leave out --ui, or set EOLENT_WEB_PACKAGE to a package that has it"
        }

    /** Null when Node.js is there and new enough, else what to do about it. */
    fun nodeProblem(folder: Path): String? {
        val result = runner.run(listOf(if (windows) "node.exe" else "node", "--version"), folder)
        val version = Regex("""^v(\d+)\.(\d+)""").find(result.stdout.trim())
        val major = version?.groupValues?.get(1)?.toInt() ?: 0
        val minor = version?.groupValues?.get(2)?.toInt() ?: 0
        val enough = major > NODE_MAJOR || (major == NODE_MAJOR && minor >= NODE_MINOR)
        return when {
            result.exitCode != 0 || version == null -> {
                "the web project needs Node.js $NODE_MAJOR.$NODE_MINOR or newer, and node was not found: " +
                    "install it (nodejs.org) and run again"
            }

            !enough -> {
                "the web project needs Node.js $NODE_MAJOR.$NODE_MINOR or newer; node is ${result.stdout.trim()}"
            }

            else -> {
                null
            }
        }
    }

    /** The next steps of the commands run that only the tool knows: the words it could not translate. */
    val next = mutableListOf<String>()

    /** Runs `eolent-web <command>` with --json: a `run` step for it, then the steps it reports, and its error. */
    fun run(
        command: String,
        arguments: List<String>,
        folder: Path,
    ): Pair<List<ReportStep>, String?> {
        val npx = if (windows) "npx.cmd" else "npx"
        val result = runner.run(listOf(npx, "--yes", "--package", packageSpec, "eolent-web", command) + arguments + "--json", folder)
        val report = runCatching { mapper.readTree(result.stdout) }.getOrNull()?.takeIf { it.has("ok") }
        val steps =
            report?.get("steps")?.toList().orEmpty().map {
                val detail = it["detail"]?.takeIf { d -> d.isString }?.asString()
                ReportStep(it["action"].asString(), it["target"].asString(), it["status"].asString(), detail)
            }
        // The other next steps of the tool this command says itself.
        next +=
            report
                ?.get("next")
                ?.values()
                .orEmpty()
                .filter { it.isString && "toTranslate" in it.asString() }
                .map { it.asString() }
        val error =
            when {
                report == null -> "eolent-web $command did not answer (exit code ${result.exitCode}): ${tail(result.stderr)}"
                !report["ok"].asBoolean() -> report["error"]?.takeIf { it.isString }?.asString() ?: "eolent-web $command failed"
                else -> null
            }
        val run = ReportStep("run", "eolent-web $command ($packageSpec)", if (error == null) "done" else "failed", error)
        return listOf(run) + steps to error
    }

    companion object {
        const val NODE_MAJOR = 22
        const val NODE_MINOR = 18
        private const val TAIL = 600
        private val mapper = JsonMapper.builder().build()

        fun tail(text: String): String = text.trim().takeLast(TAIL).ifEmpty { "no output" }
    }
}

/**
 * `eolent web add [--auth oidc|own|proxy]` writes the application's web project into `web/` (`@eolent/web`'s template, the same
 * one the .NET stack writes), its development server pointed at the host on port 8081. `eolent web sync` writes the
 * host's API description without a database (`./gradlew eolentOpenApi`) and regenerates the web project's typed client.
 */
internal class WebCommand(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
    private val runner: ToolRunner,
) {
    private val windows = System.getProperty("os.name").lowercase(Locale.ROOT).startsWith("windows")

    fun run(): Report {
        val sub = args.positional.getOrNull(1)
        val command = "web ${sub.orEmpty()}".trim()
        val auth = args.option("auth") ?: "oidc"
        val problem = usageProblem(sub, auth)
        if (problem != null) {
            return Report("usage", ok = false, dryRun = args.dryRun, steps = emptyList(), error = "$problem; see `eolent help`")
        }
        val app = Application.at(workingDirectory) ?: return failed(command, Application.NOT_AN_APPLICATION)
        val web = app.root.resolve(WEB)
        if (sub == "sync" && !Files.isRegularFile(web.resolve("package.json"))) {
            return failed(command, "there is no web project in $WEB: eolent web add first")
        }
        if (sub == "add" && auth == "proxy") tool.proxyProblem()?.let { return failed(command, it) }
        if (args.dryRun) return Report(command, ok = true, dryRun = true, steps = planned(sub == "add"), error = null)
        tool.nodeProblem(app.root)?.let { return failed(command, it) }
        return if (sub == "add") add(app, auth) else sync(app)
    }

    private fun usageProblem(
        sub: String?,
        auth: String,
    ): String? =
        when {
            sub != "add" && sub != "sync" -> "give the web command: eolent web add, or eolent web sync"
            args.positional.size > 2 -> "unexpected '${args.positional[2]}'"
            auth != "oidc" && auth != "own" && auth != "proxy" -> "--auth is oidc, own or proxy"
            else -> null
        }

    private fun planned(add: Boolean): List<ReportStep> =
        if (add) {
            listOf(ReportStep("run", "eolent-web add (${tool.packageSpec})", "planned", "writes $WEB/"))
        } else {
            listOf(
                ReportStep("run", "${gradlew()} eolentOpenApi", "planned", "writes $OPENAPI"),
                ReportStep("run", "eolent-web sync (${tool.packageSpec})", "planned", "writes $WEB/openapi/v1.json, the client"),
            )
        }

    private fun add(
        app: Application,
        auth: String,
    ): Report {
        val arguments =
            listOf("--web", WEB, "--name", app.name, "--eolent-version", tool.kitVersion, "--api-url", API_URL, "--auth", auth)
        val (steps, error) = tool.run("add", arguments, app.root)
        // With the application's own tokens the login is the application's own; the identity module already answers me/access.
        val login =
            listOf(
                "write the login, POST /api/v1/login, in your application: your accounts and passwords, so it is yours to write. " +
                    "$WEB/README.md says what the form sends and expects. It answers a token of OwnTokenIssuer with the account's " +
                    "e-mail, and says it is verified only when it is: an invited person is bound by that address. " +
                    "The token's subject is the account's id, never one given to another account; " +
                    "with tenancy multi it carries tenant_id (without it a token is a host operator's). " +
                    "Do not set eolent.identity.sign-in.principal-id-issuers. " +
                    "How: https://github.com/eolent/eolent-kotlin/blob/main/docs/own-sign-in.md",
            ).takeIf { auth == "own" }.orEmpty()
        val next =
            listOf(
                "cd $WEB && npm install",
                "eolent web sync",
                "cd $WEB && npm run dev    (http://localhost:5173, with the host running)",
                when (auth) {
                    "own" -> {
                        "deploy/.env: COMPOSE_PROFILES=web    (Caddy serves the web project, see DEPLOYMENT.md)"
                    }

                    // Behind a proxy: the host verifies the proxy's tokens; the web project goes to the proxy's /login and /logout.
                    "proxy" -> {
                        "deploy/.env: COMPOSE_PROFILES=web, EOLENT_JWT_ISSUER_URI and EOLENT_JWT_AUDIENCE of your proxy, which goes in " +
                            "front of the web project and the host    (the hub guide \"Using your company's sign-in and permission services\")"
                    }

                    else -> {
                        "deploy/.env: COMPOSE_PROFILES=web, WEB_CLIENT_ID and WEB_SCOPE    (Caddy serves the web project, see DEPLOYMENT.md)"
                    }
                },
            ) + login
        return Report("web add", ok = error == null, dryRun = false, steps = steps, error = error, next = next.takeIf { error == null })
    }

    private fun sync(app: Application): Report {
        // A generated application asks for the Eolent artifacts of EOLENT_REPOSITORY first when it is set (a release that is
        // not on Maven Central yet).
        val repository =
            System
                .getenv("EOLENT_REPOSITORY")
                ?.takeIf { it.isNotBlank() }
                ?.let { listOf("-Peolent.repository=$it") }
                .orEmpty()
        val export = runner.run(listOf(app.root.resolve(gradlew()).toString(), "eolentOpenApi", "-q") + repository, app.root)
        val exported = export.exitCode == 0 && Files.isRegularFile(app.root.resolve(OPENAPI))
        val gradleStep =
            ReportStep(
                "run",
                "${gradlew()} eolentOpenApi",
                if (exported) "done" else "failed",
                if (exported) "wrote $OPENAPI" else WebTool.tail(export.stderr + export.stdout),
            )
        if (!exported) {
            return Report("web sync", ok = false, dryRun = false, steps = listOf(gradleStep), error = "the API description was not written")
        }
        val (steps, error) = tool.run("sync", listOf("--web", WEB, "--openapi", OPENAPI), app.root)
        val buttons = if (error == null) ImportButtonAdder(app.root, tool, dryRun = false).addAll() else ImportButtons()
        val failure = error ?: buttons.error
        val next = buttons.notes + "cd $WEB && npm run typecheck && npm test"
        val all = listOf(gradleStep) + steps + buttons.steps
        val done = next.takeIf { failure == null }
        return Report("web sync", ok = failure == null, dryRun = false, steps = all, error = failure, next = done)
    }

    private fun gradlew(): String = if (windows) "gradlew.bat" else "./gradlew"

    private fun failed(
        command: String,
        problem: String,
    ) = Report(command, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    companion object {
        const val WEB = "web"
        const val OPENAPI = "build/openapi/v1.json"

        /** Where a generated host listens in development (the template's server.port). */
        const val API_URL = "http://localhost:8081"
    }
}

/** The first @eolent/web that writes a web project behind a proxy (`add --auth proxy`). */
internal const val FIRST_PROXY_WEB: String = "0.2.0-alpha.7"

/** The first @eolent/web with `collection-action`, the button of an action on the whole collection. */
internal const val FIRST_COLLECTION_ACTION_WEB: String = "0.2.0-alpha.14"

/** The first @eolent/web that keeps a long text out of the list, shows the groups of a definition and a read-only field. */
internal const val FIRST_LONG_TEXT_WEB: String = "0.2.0-alpha.21"

/** The first @eolent/web that knows the field type `json`. */
internal const val FIRST_JSON_WEB: String = "0.2.0-alpha.21"

/** The first @eolent/web with `soft-delete`. */
internal const val FIRST_SOFT_DELETE_SCREENS_WEB: String = "0.2.0-alpha.21"

/** The first @eolent/web whose screens show and edit the lines of a record (`lines` of the definition). */
internal const val FIRST_LINES_WEB: String = "0.2.0-alpha.21"

/** The first @eolent/web that reads `"history": true` of a definition; an older one refuses a property it does not know. */
internal const val FIRST_HISTORY_WEB: String = "0.2.0-alpha.21"

/** The first @eolent/web that reads `"bulk"` of a definition: its lists choose rows. */
internal const val FIRST_BULK_WEB: String = "0.2.0-alpha.21"

private val PRERELEASES = listOf("alpha", "beta", "rc")

/**
 * Whether [version] comes before [threshold] (SemVer with `-alpha.N`, `-beta.N`, `-rc.N` or none); a version that cannot be
 * read is not judged.
 */
internal fun isOlder(
    version: String,
    threshold: String,
): Boolean {
    fun parse(text: String): List<Int>? {
        val match = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-(alpha|beta|rc)\.(\d+))?$""").matchEntire(text) ?: return null
        val (major, minor, patch, label, number) = match.destructured
        // A release comes after every prerelease of its version.
        val pre = if (label.isEmpty()) Int.MAX_VALUE else PRERELEASES.indexOf(label) * PRERELEASE_RANK + number.toInt()
        return listOf(major.toInt(), minor.toInt(), patch.toInt(), pre)
    }
    val given = parse(version) ?: return false
    val first = parse(threshold) ?: return false
    return given.zip(first).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a < b } ?: false
}

private const val PRERELEASE_RANK = 1_000_000
