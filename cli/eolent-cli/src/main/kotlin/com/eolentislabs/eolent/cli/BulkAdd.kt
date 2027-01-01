package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/**
 * `eolent bulk add <Module> <Entity>`: delete, change and restore several records of an entity that exists in one request
 * (hub spec/many-rows.md). It reads the entity from its manifest and definition and writes a controller of its own, a test,
 * the permissions, `"bulk": true` in the module's manifest and `bulk` in the definition (`entity add --bulk` does the same
 * for a new entity, through [Bulks]).
 */
internal class BulkAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    fun run(): Report {
        val words = args.positional
        val (module, entity) = words.getOrNull(MODULE_AT) to words.getOrNull(ENTITY_AT)
        if (module == null || entity == null || words.size > WORDS) {
            return failed("give the module and the entity: eolent bulk add <Module> <Entity>")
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
        val definition = Histories.definition(app.root, names, entity)
        val (shape, problem) = Bulks.shape(names, manifest, entity, definition)
        if (shape == null) return failed(checkNotNull(problem))
        val plan = FilePlan(workingDirectory, args.dryRun)
        val row =
            "modules/${names.kebab}/${names.kebab}-infrastructure/src/main/kotlin/${names.pkg.replace('.', '/')}/infrastructure/" +
                "Jpa${entity}Store.kt"
        if (shape.restorePermission != null) {
            versionedRow(plan, app, row)?.let { return failed(it) }
        }
        val referred = DefinitionReader.referred(names, manifest, entity)
        val next =
            Bulks.plan(plan, workingDirectory, names, manifest, shape, referred, tool.bulkProblem()) {
                DefinitionReader.referred(names, manifest, it)
            }
        plan.commit(COMMAND)?.let { return it }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    // A soft-deletable row written before rows moved their version at a delete is changed; the problem when it cannot be.
    private fun versionedRow(
        plan: FilePlan,
        app: Application,
        path: String,
    ): String? {
        val file = app.root.resolve(path)
        if (!Files.isRegularFile(file)) return "$path is missing: it is written by entity add"
        return when (val result = VersionedRows.edit(path).apply(Files.readString(file))) {
            is Applied.Changed -> {
                plan.change(path, result.text.toByteArray(), "a delete and a restore move the row's version")
                null
            }

            is Applied.Already -> {
                null
            }

            is Applied.Stuck -> {
                "$path: ${result.reason}"
            }
        }
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "bulk add"

        /** `bulk`, `add`, the module, the entity. */
        const val WORDS = 4
        const val MODULE_AT = 2
        const val ENTITY_AT = 3
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/** A property that `change-many` may set, with the type of its JSON value (a name of `BulkType`). */
internal data class BulkSetProperty(
    val name: String,
    val type: String,
)

/** What the operations over many records of an entity are made of: its operations on one record and their permissions. */
internal data class BulkShape(
    val entity: String,
    val plural: String,
    val route: ApiRoute,
    val operationPrefix: String,
    val deletePermission: String?,
    val updatePermission: String?,
    val restorePermission: String?,
    val properties: List<BulkSetProperty>,
    /** The properties of the update that `change-many` does not set: the unique key and secrets. */
    val excluded: List<String>,
)

/** What `bulk add` and `entity add --bulk` share. */
internal object Bulks {
    private val nodes = JsonNodeFactory.instance
    private val mapper = JsonMapper.builder().build()

    /** The operations of [entity] and their permissions, from [manifest] and its [definition]; or why there are none for many. */
    fun shape(
        module: ModuleNames,
        manifest: JsonNode,
        entity: String,
        definition: JsonNode?,
    ): Pair<BulkShape?, String?> {
        val declared = manifest["entities"].first { it["name"]?.asString() == entity }
        if (declared["linesOf"] != null) {
            return null to "$entity is lines: lines are changed and removed through their record, so they have no operations over many"
        }
        val plural =
            Histories.plural(manifest, entity)
                ?: return null to "module.json has no read of one $entity: not an entity made by eolent entity add"
        if (definition == null) {
            return null to
                "${EntityDefinitions.path(module, entity)} is missing: it says which properties $entity has, and eolent entity add " +
                "writes it"
        }
        val route = ApiRoute.of(manifest, entity, plural)
        val own = manifest["operations"].filter { it["entity"]?.asString() == entity }

        fun permission(
            method: String,
            path: String,
        ) = own.firstOrNull { it["method"]?.asString() == method && it["path"]?.asString() == path }?.get("permission")?.asString()

        val delete = permission("DELETE", route.item)
        val (properties, excluded) = properties(module, manifest, plural, definition)
        val update = permission("PATCH", route.item)?.takeIf { properties.isNotEmpty() }
        if (delete == null && update == null) {
            return null to
                "$entity has neither a delete nor an update with a property that many records can be given (a unique key, a " +
                "secret and lines cannot), so there is nothing to do for many at once"
        }
        val prefix =
            own
                .firstNotNullOfOrNull { it["operationId"]?.asString()?.takeIf { id -> id.endsWith("List") } }
                ?.removeSuffix("List")
                ?: (EntityNames.camel(module.kebab) + plural)
        val restore = delete?.let { permission("POST", "${route.item}/actions/restore") }
        return BulkShape(entity, plural, route, prefix, delete, update, restore, properties, excluded) to null
    }

    private fun properties(
        module: ModuleNames,
        manifest: JsonNode,
        plural: String,
        definition: JsonNode,
    ): Pair<List<BulkSetProperty>, List<String>> {
        val taken = manifest["errors"]?.mapNotNull { it["code"]?.asString() }.orEmpty().toSet()
        val properties = mutableListOf<BulkSetProperty>()
        val excluded = mutableListOf<String>()
        for (field in definition["fields"]?.values() ?: emptyList()) {
            val name = field["name"].asString()
            val type = field["type"].asString()
            val key = "${module.pascal}.$plural.${name.replaceFirstChar { it.uppercaseChar() }}Taken" in taken
            if (type == "secret" || key) {
                excluded += name
            } else {
                properties +=
                    BulkSetProperty(
                        name,
                        when (type) {
                            "int", "long" -> "INTEGER"
                            "decimal" -> "NUMBER"
                            "bool" -> "BOOLEAN"
                            else -> "STRING"
                        },
                    )
            }
        }
        return properties to excluded
    }

    /** The `bulk` block of the web definition: what `change-many` may set. */
    fun block(shape: BulkShape): ObjectNode {
        val block = nodes.objectNode()
        if (shape.updatePermission != null) {
            val change = block.putArray("change")
            shape.properties.forEach { change.add(it.name) }
        }
        return block
    }

    /**
     * Plans everything the operations over many records need into [plan]: the controller and the test from the template,
     * and the permissions, the entity and the operations in the manifest (changed in [manifest], which the caller writes
     * unless [writeManifest]). Returns what to do next.
     */
    @Suppress("LongParameterList")
    fun plan(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        manifest: ObjectNode,
        shape: BulkShape,
        referred: ReferredEntity,
        /** Why the definition cannot say bulk with this release's @eolent/web, or null. */
        webProblem: String?,
        writeManifest: Boolean = true,
        referredOf: (String) -> ReferredEntity,
    ): List<String> {
        val tests = ReferenceTests(referred, module.pkg, create = false, referredOf)
        val seeded = Isolation.seeded(module.app)
        val operations = EntityOperations()
        val values =
            module.values() + tests.values() + BulkCode.values(module, shape)
        val flags =
            tests.flags() + Isolation.flags(seeded, operations) +
                setOfNotNull("Soft".takeIf { shape.restorePermission != null }, "Delete".takeIf { shape.deletePermission != null })
        val engine = TemplateEngine(values, flags)
        // A file that is there is kept: its author may have changed it.
        Templates.index("bulk").forEach { path ->
            plan.add(
                engine.render(path).removeSuffix(".tmpl"),
                engine.render(String(Templates.resource("${Templates.ROOT}/bulk/$path"), Charsets.UTF_8)).toByteArray(),
                whenMissing = true,
            )
        }
        addToManifest(manifest, module, shape)
        if (writeManifest) {
            plan.change(
                root.relativize(module.manifest).toString(),
                Manifests.text(manifest),
                "the operations over many ${shape.plural} and their permissions",
            )
        }
        val web = markDefinition(plan, root, module, shape, webProblem)
        return next(module, shape) +
            listOfNotNull(Isolation.hint(module.app, seeded), web, "./gradlew build    (the generated test runs on a real database)")
    }

    private fun next(
        module: ModuleNames,
        shape: BulkShape,
    ): List<String> {
        val group = "${module.pascal}.${shape.plural}"
        val actions =
            listOfNotNull(
                "delete-many".takeIf { shape.deletePermission != null },
                "change-many".takeIf { shape.updatePermission != null },
                "restore-many".takeIf { shape.restorePermission != null },
            )
        val permissions =
            listOfNotNull(
                "$group.DeleteMany".takeIf { shape.deletePermission != null },
                "$group.ChangeMany".takeIf { shape.updatePermission != null },
            )
        val body = """{"items":[{"id":"...","version":"..."}]}"""
        val given = permissions.joinToString(" and ")
        return listOfNotNull(
            "POST ${shape.route.collection}/actions/${actions.joinToString()} with $body (change-many also \"set\"): give $given " +
                "to who may; the permission for one record is needed too",
            shape.excluded.takeIf { it.isNotEmpty() && shape.updatePermission != null }?.let {
                "change-many does not set ${it.joinToString()}"
            },
        )
    }

    private fun addToManifest(
        manifest: ObjectNode,
        module: ModuleNames,
        shape: BulkShape,
    ) {
        val group = "${module.pascal}.${shape.plural}"
        val words = EntityNames.words(shape.plural).joinToString(" ")
        val permissions = manifest.withArray("permissions")

        fun permission(
            name: String,
            display: String,
        ) {
            if (permissions.any { it["name"]?.asString() == name }) return
            permissions.add(
                nodes
                    .objectNode()
                    .put("name", name)
                    .put("displayName", display)
                    .put("parent", group),
            )
        }
        if (shape.deletePermission != null) {
            permission("$group.DeleteMany", (if (shape.restorePermission == null) "Delete" else "Delete and restore") + " many $words")
        }
        if (shape.updatePermission != null) permission("$group.ChangeMany", "Change many $words")
        (manifest["entities"].first { it["name"]?.asString() == shape.entity } as ObjectNode).put("bulk", true)
        val operations = manifest.withArray("operations")

        fun operation(
            suffix: String,
            action: String,
            permission: String,
            description: String,
        ) {
            val id = "${shape.operationPrefix}$suffix"
            if (operations.any { it["operationId"]?.asString() == id }) return
            operations.add(
                nodes
                    .objectNode()
                    .put("operationId", id)
                    .put("method", "POST")
                    .put("path", "${shape.route.collection}/actions/$action")
                    .put("description", "$description, all of them or none. A wrong record is reported in errors, with 200.")
                    .put("permission", permission)
                    .put("entity", shape.entity),
            )
        }
        if (shape.deletePermission != null) operation("DeleteMany", "delete-many", "$group.DeleteMany", "Delete several records")
        if (shape.updatePermission != null) {
            operation("ChangeMany", "change-many", "$group.ChangeMany", "Give several records the same values")
        }
        if (shape.restorePermission != null) {
            operation("RestoreMany", "restore-many", "$group.DeleteMany", "Restore several deleted records")
        }
    }

    // The web definition of the entity says bulk, so that its list chooses rows. Returns what to say when it cannot.
    private fun markDefinition(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        shape: BulkShape,
        webProblem: String?,
    ): String? {
        val path = EntityDefinitions.path(module, shape.entity)
        val definition = Histories.definition(root, module, shape.entity) ?: return null
        if (definition["bulk"] != null) return null
        webProblem?.let { return it }
        definition.set("bulk", block(shape))
        plan.change(path, EntityDefinitions.text(definition), "the definition of ${shape.entity} for the web project: bulk")
        return "the screens of ${shape.entity} that were written before choose no rows: delete the list page and write it again, " +
            "or copy the parts from a new one"
    }
}
