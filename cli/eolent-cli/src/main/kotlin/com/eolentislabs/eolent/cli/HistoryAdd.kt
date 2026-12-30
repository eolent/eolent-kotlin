package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent history add <Module> <Entity>`: a history on every record of an entity that exists (hub spec/history.md): who
 * changed it, when, and the old and new values, read from the audit log. It writes the controller of the operation, a
 * test, the permission and `"history": true` in the module's manifest and in the entity's definition
 * (`entity add --history` does the same for a new entity, through [Histories]).
 */
internal class HistoryAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    fun run(): Report {
        val words = args.positional
        val (module, entity) = words.getOrNull(MODULE_AT) to words.getOrNull(ENTITY_AT)
        if (module == null || entity == null || words.size > WORDS) {
            return failed("give the module and the entity: eolent history add <Module> <Entity>")
        }
        if (!module.matches(PASCAL) || !entity.matches(PASCAL)) return failed("give the module and the entity as one PascalCase word each")
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val names = ModuleNames(module, app)
        val manifest =
            Manifests.read(names.manifest)
                ?: return failed("there is no module $module: eolent module add $module first")
        if (!Manifests.hasEntity(manifest, entity)) {
            return failed("the module $module has no entity $entity: eolent entity add $entity --module $module first")
        }
        Histories.problem(workingDirectory, manifest, entity)?.let { return failed(it) }
        val plural =
            checkNotNull(Histories.plural(manifest, entity)) { "problem() found the read of $entity" }
        val plan = FilePlan(workingDirectory, args.dryRun)
        val referred = DefinitionReader.referred(names, manifest, entity)
        val next =
            Histories.plan(
                plan,
                workingDirectory,
                names,
                manifest,
                entity,
                plural,
                referred,
                Histories.definition(app.root, names, entity),
                tool.historyProblem(),
            ) { DefinitionReader.referred(names, manifest, it) }
        plan.commit(COMMAND)?.let { return it }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "history add"

        /** `history`, `add`, the module, the entity. */
        const val WORDS = 4
        const val MODULE_AT = 2
        const val ENTITY_AT = 3
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/** A property that holds the id of a record whose name a history gives. */
internal data class HistoryLink(
    val property: String,
    val target: String,
    val plural: String,
    /** The text property that names a row of the target. */
    val display: String,
    val optional: Boolean,
    val soft: Boolean,
    /** The lines entity whose entries hold the property, when it is not the record itself. */
    val entity: String? = null,
)

/** What `history add`, `entity add --history` and `entity add --lines-of` share. */
internal object Histories {
    private val nodes = JsonNodeFactory.instance
    private val mapper = JsonMapper.builder().build()

    /** The plural of [entity], from the permission of its read by id; null when the module has no such operation. */
    fun plural(
        manifest: JsonNode,
        entity: String,
    ): String? =
        manifest["operations"]
            ?.firstOrNull {
                it["entity"]?.asString() == entity &&
                    it["method"]?.asString() == "GET" &&
                    it["path"]?.asString().orEmpty().endsWith("}") &&
                    it["permission"]?.asString().orEmpty().endsWith(".Read")
            }?.get("permission")
            ?.asString()
            ?.split('.')
            ?.getOrNull(1)

    /** Why [entity] cannot have a history (hub spec/history.md section 1), or null. */
    fun problem(
        root: Path,
        manifest: JsonNode,
        entity: String,
    ): String? {
        val declared = manifest["entities"].first { it["name"]?.asString() == entity }
        val build =
            root
                .resolve("build.gradle.kts")
                .takeIf(Files::isRegularFile)
                ?.let(Files::readString)
                .orEmpty()
        return when {
            declared["linesOf"] != null -> {
                "$entity is lines: its changes are in the history of its record"
            }

            declared["auditing"]?.asBoolean() == false || declared["tenancy"]?.asString() == "none" -> {
                "$entity must be audited tenant data to have a history"
            }

            "libs.eolent.audit" !in build -> {
                "a history is read from the audit log, and the host does not have the audit module: add " +
                    "implementation(libs.eolent.audit) to build.gradle.kts first"
            }

            plural(manifest, entity) == null -> {
                "module.json has no read of one $entity: not an entity made by eolent entity add"
            }

            else -> {
                null
            }
        }
    }

    /** The definition of [entity] on disk, or null. */
    fun definition(
        root: Path,
        module: ModuleNames,
        entity: String,
    ): ObjectNode? {
        val file = root.resolve(EntityDefinitions.path(module, entity))
        return runCatching { mapper.readTree(Files.readString(file)) as? ObjectNode }.getOrNull()
    }

    /**
     * Plans everything the history of [entity] needs into [plan]: the controller and the test from the template and the
     * manifest's permission, entity and operation (changed in [manifest], which the caller writes unless [writeManifest]).
     * [definition] is the entity's, for the names of the linked records. Returns what to do next.
     */
    @Suppress("LongParameterList")
    fun plan(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        manifest: ObjectNode,
        entity: String,
        plural: String,
        referred: ReferredEntity,
        definition: JsonNode?,
        /** Why the definition cannot say history with this release's @eolent/web, or null. */
        webProblem: String?,
        writeManifest: Boolean = true,
        referredOf: (String) -> ReferredEntity,
    ): List<String> {
        val route = ApiRoute.of(manifest, entity, plural)
        val tests = ReferenceTests(referred, module.pkg, create = false, referredOf)
        val seeded = Isolation.seeded(module.app)
        val links = HistoryLinks.of(root, module, manifest, definition)
        val values =
            module.values() + tests.values() +
                code(module, entity, plural, referred.owned == EntityField.OWNED_PERSON, links) +
                values(module, entity, plural, route)
        val engine = TemplateEngine(values, tests.flags() + Isolation.flags(seeded, EntityOperations()))
        // A file that is there is kept: its author, or a later command that adds lines, may have changed it.
        Templates.index("history").forEach { path ->
            plan.add(
                engine.render(path).removeSuffix(".tmpl"),
                engine.render(String(Templates.resource("${Templates.ROOT}/history/$path"), Charsets.UTF_8)).toByteArray(),
                whenMissing = true,
            )
        }
        addToManifest(manifest, module, entity, plural, route)
        if (writeManifest) {
            plan.change(
                root.relativize(module.manifest).toString(),
                Manifests.text(manifest),
                "the history of $entity: the permission, the operation and the dependency on the audit module",
            )
        }
        val web = markDefinition(plan, root, module, entity, webProblem)
        return listOfNotNull(
            Isolation.hint(module.app, seeded),
            "give ${module.pascal}.$plural.ReadHistory to the people who may see who changed a $entity and the earlier values; " +
                "they need ${module.pascal}.$plural.Read too (GET ${route.item}/history)",
            "the history goes back as far as the audit log is kept; say so to its readers",
            web,
            "./gradlew build    (the generated test runs on a real database)",
        )
    }

    /** The template values that are code: the imports, the use cases and the description of the history. */
    fun code(
        module: ModuleNames,
        entity: String,
        plural: String,
        personOwned: Boolean,
        links: List<HistoryLink>,
    ): Map<String, String> {
        val imports =
            sortedSetOf(
                "com.eolentislabs.eolent.web.api.HistoryQuery",
                "com.eolentislabs.eolent.web.api.RecordHistory",
                "com.eolentislabs.eolent.web.api.RecordHistoryEndpoints",
                "com.eolentislabs.eolent.web.api.RecordHistoryPage",
                "com.eolentislabs.eolent.web.security.EolentOperation",
                "${module.pkg}.application.$plural",
            )
        val useCases = linkedMapOf(variableOf(plural) to plural)
        for (link in links) {
            imports += "com.eolentislabs.eolent.web.api.HistoryReference"
            imports += "${module.pkg}.application.${link.target}Query"
            imports += "${module.pkg}.application.${link.plural}"
            useCases[variableOf(link.plural)] = link.plural
        }
        val arguments = mutableListOf("\"${module.kebab}\"", "\"$entity\"")
        if (links.isNotEmpty()) {
            val each = links.joinToString("\n") { HistoryLinks.code(module, it) }
            arguments += "references =\n                listOf(\n$each\n                )"
        }
        if (personOwned) arguments += "people = listOf(\"${EntityField.ownerOf(EntityField.OWNED_PERSON).name}\")"
        return mapOf(
            "HistoryImports" to imports.joinToString("\n") { "import $it" },
            "HistoryUseCases" to useCases.entries.joinToString("\n") { (variable, type) -> "    private val $variable: $type," },
            "HistoryDefinition" to
                "    private val history =\n        RecordHistory(\n" +
                arguments.joinToString("") { "            $it,\n" } +
                "        )",
        )
    }

    /**
     * The controller of the history as this command writes it: its path and its content. `entity add --lines-of` asks for
     * it before and after the lines are in the definition, to bring a controller nobody changed up to date.
     */
    @Suppress("LongParameterList")
    fun controller(
        root: Path,
        module: ModuleNames,
        manifest: JsonNode,
        entity: String,
        plural: String,
        personOwned: Boolean,
        definition: JsonNode?,
    ): Pair<String, ByteArray> {
        val route = ApiRoute.of(manifest, entity, plural)
        val engine =
            TemplateEngine(
                module.values() + code(module, entity, plural, personOwned, HistoryLinks.of(root, module, manifest, definition)) +
                    values(module, entity, plural, route),
                emptySet(),
            )
        val path = Templates.index("history").single { it.endsWith("Controller.kt.tmpl") }
        val content = engine.render(String(Templates.resource("${Templates.ROOT}/history/$path"), Charsets.UTF_8))
        return engine.render(path).removeSuffix(".tmpl") to content.toByteArray()
    }

    /**
     * The entries of lines added to a record are in its history already; the names of the records the lines refer to are
     * added to its controller, when that is as `history add` wrote it. Plans that into [plan].
     */
    fun lines(
        plan: FilePlan,
        root: Path,
        shape: LinesShape,
        before: ObjectNode,
        after: ObjectNode,
    ) {
        fun written(definition: ObjectNode) =
            controller(
                root,
                shape.module,
                shape.manifest,
                shape.parent,
                shape.parentPlural,
                DefinitionReader.referred(shape.module, shape.manifest, shape.parent).owned == EntityField.OWNED_PERSON,
                definition,
            )
        val (path, old) = written(before)
        val file = root.resolve(path)
        val content = written(after).second
        if (!Files.isRegularFile(file) || content.contentEquals(old)) return
        if (Files.readAllBytes(file).contentEquals(old)) {
            plan.change(path, content, "the names of the records the lines refer to, in the history of ${shape.parent}")
        } else {
            plan.steps +=
                ReportStep(
                    "edit",
                    path,
                    "skipped",
                    "the history of ${shape.parent} gives the ids of the records its lines refer to without their names: " +
                        "add a HistoryReference with entity = \"${shape.line}\" for each",
                )
        }
    }

    private fun values(
        module: ModuleNames,
        entity: String,
        plural: String,
        route: ApiRoute,
    ): Map<String, String> =
        mapOf(
            "Entity" to entity,
            "entity" to route.variable,
            "entityWords" to EntityNames.words(entity).joinToString(" "),
            "Plural" to plural,
            "plural" to variableOf(plural),
            "path" to route.path,
            "operationPrefix" to EntityNames.camel(module.kebab) + plural,
        )

    private fun addToManifest(
        manifest: ObjectNode,
        module: ModuleNames,
        entity: String,
        plural: String,
        route: ApiRoute,
    ) {
        val group = "${module.pascal}.$plural"
        val permission = "$group.ReadHistory"
        val permissions = manifest.withArray("permissions")
        if (permissions.none { it["name"]?.asString() == permission }) {
            permissions.add(
                nodes
                    .objectNode()
                    .put("name", permission)
                    .put("displayName", "Read the history of ${EntityNames.words(plural).joinToString(" ")}")
                    .put("parent", group),
            )
        }
        (manifest["entities"].first { it["name"]?.asString() == entity } as ObjectNode).put("history", true)
        val id = "${EntityNames.camel(module.kebab)}${plural}History"
        val operations = manifest.withArray("operations")
        if (operations.none { it["operationId"]?.asString() == id }) {
            operations.add(
                nodes
                    .objectNode()
                    .put("operationId", id)
                    .put("method", "GET")
                    .put("path", "${route.item}/history")
                    .put("description", "Who changed the record and when, newest first.")
                    .put("permission", permission)
                    .put("entity", entity),
            )
        }
        val dependencies = manifest.withArray("dependencies")
        if (dependencies.none { it["name"]?.asString() == "audit" }) {
            dependencies.add(nodes.objectNode().put("name", "audit").put("versionRange", ">=" + version(module)))
        }
    }

    private fun version(module: ModuleNames): String =
        runCatching { mapper.readTree(Files.readString(module.app.root.resolve("eolent.json")))["eolentVersion"]?.asString() }.getOrNull()
            ?: CliApp.cliVersion

    // The web definition of the entity says history, so that the record's page gets a History part. Returns what to say
    // when it cannot.
    private fun markDefinition(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        entity: String,
        webProblem: String?,
    ): String? {
        val path = EntityDefinitions.path(module, entity)
        val definition = definition(root, module, entity) ?: return null
        if (definition["history"]?.asBoolean() == true) return null
        webProblem?.let { return it }
        definition.put("history", true)
        plan.change(path, EntityDefinitions.text(definition), "the definition of $entity for the web project: history")
        return "the screens of $entity that were written before get the history by hand, or delete the page and write them again"
    }
}

/** The properties of a record and of its lines that hold the id of a record whose name a history can give. */
internal object HistoryLinks {
    /** The `HistoryReference` of [link] in a controller. */
    fun code(
        module: ModuleNames,
        link: HistoryLink,
    ): String {
        val rows = variableOf(link.plural)
        val named =
            if (link.optional) {
                ".mapNotNull { row -> row.${link.display}?.let { row.id to it } }.toMap()"
            } else {
                ".associate { it.id to it.${link.display} }"
            }
        val lines =
            buildList {
                add("HistoryReference(")
                add("    \"${link.property}\",")
                add("    \"${module.pascal}.${link.plural}.Read\",")
                add("    { ids, ${if (link.soft) "deleted" else "_"} ->")
                add("        val query = ${link.target}Query(ids = ids.toList(), limit = ids.size)")
                if (link.soft) {
                    add("        val live = $rows.list(query, false).first")
                    add("        val gone = if (deleted) $rows.list(query.copy(deleted = true), false).first else emptyList()")
                    add("        (live + gone)$named")
                } else {
                    add("        $rows")
                    add("            .list(query, false)")
                    add("            .first")
                    if (link.optional) {
                        add("            .mapNotNull { row -> row.${link.display}?.let { row.id to it } }")
                        add("            .toMap()")
                    } else {
                        add("            $named")
                    }
                }
                add("    },")
                if (link.soft) add("    restorePermission = \"${module.pascal}.${link.plural}.Restore\",")
                link.entity?.let { add("    entity = \"$it\",") }
                add("),")
            }
        return lines.joinToString("\n") { "                    $it" }
    }

    /**
     * The linked records whose names a history gives: the references of [definition] and of its lines whose target is
     * named by a text property and can be read by id.
     */
    fun of(
        root: Path,
        module: ModuleNames,
        manifest: JsonNode,
        definition: JsonNode?,
    ): List<HistoryLink> {
        fun within(
            block: JsonNode?,
            lines: String?,
        ): List<HistoryLink> =
            block
                ?.get("references")
                ?.properties()
                ?.mapNotNull { (property, reference) -> link(root, module, manifest, definition, property, reference, lines) }
                .orEmpty()
        val lines = definition?.get("lines")
        return within(definition, null) + within(lines, lines?.get("entity")?.asString())
    }

    @Suppress("LongParameterList")
    private fun link(
        root: Path,
        module: ModuleNames,
        manifest: JsonNode,
        own: JsonNode?,
        property: String,
        reference: JsonNode,
        lines: String?,
    ): HistoryLink? {
        val target = reference["entity"]?.asString() ?: return null
        val plural = Histories.plural(manifest, target) ?: return null
        val display = reference["display"]?.asString() ?: return null
        // A reference of the entity to itself: its own definition is the one at hand, on disk or not yet.
        val named = own?.takeIf { it["entity"]?.asString() == target } ?: Histories.definition(root, module, target)
        val field =
            named
                ?.get("fields")
                ?.firstOrNull { it["name"]?.asString() == display && it["type"]?.asString() == "string" }
                ?: return null
        val soft = manifest["entities"].any { it["name"]?.asString() == target && it["softDelete"]?.asBoolean() == true }
        return HistoryLink(property, target, plural, display, field["required"]?.asBoolean() != true, soft, lines)
    }
}

internal fun variableOf(plural: String): String = plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
