package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent import add <Module> --entity <Entity>`: the import of an entity that exists (hub spec/import.md, ADR 0041),
 * also one changed by hand. `entity add` and `module add` give a new entity the same, through [Imports].
 */
internal class ImportAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    @Suppress("ReturnCount")
    fun run(): Report {
        val module = args.positional.getOrNull(MODULE_AT)
        val entity = args.option("entity")
        if (module == null || entity == null || args.positional.size > WORDS) {
            return failed("give the module and the entity: eolent import add <Module> --entity <Entity>")
        }
        if (!module.matches(PASCAL) || !entity.matches(PASCAL)) return failed("give the module and the entity as one PascalCase word each")
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val names = ModuleNames(module, app)
        val manifest =
            Manifests.read(names.manifest)
                ?: return failed("there is no module $module: eolent module add $module first")
        val plan = FilePlan(workingDirectory, args.dryRun)
        val added = Imports(plan, workingDirectory, names, manifest).add(entity) { DefinitionReader.referred(names, manifest, entity) }
        added.problem?.let { return failed(it) }
        if (added.written) {
            plan.change(
                workingDirectory.relativize(names.manifest).toString(),
                Manifests.text(manifest),
                "the import of $entity: its permission and operation",
            )
        }
        plan.commit(COMMAND)?.let { return it }
        val buttons =
            ImportButtonAdder(app.root, tool, args.dryRun)
                .add(EntityDefinitions.path(names, entity), names.pascal, entity)
        val again = "eolent web sync    (the import is written; this tries the screen's button again)"
        val next =
            added.next + buttons.notes +
                listOfNotNull(
                    "eolent web sync    (the button calls the import, which the host's API description must have)".takeIf { buttons.ran },
                    again.takeIf { buttons.error != null },
                )
        val steps = plan.steps + added.steps + buttons.steps
        return Report(COMMAND, ok = buttons.error == null, dryRun = args.dryRun, steps = steps, error = buttons.error, next = next)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "import add"

        /** `import`, `add`, the module. */
        const val WORDS = 3
        const val MODULE_AT = 2
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/** What planning an import gave: [problem] stops it with nothing planned; [written] is false when the entity has one. */
internal data class AddedImport(
    val problem: String? = null,
    val written: Boolean = false,
    val next: List<String> = emptyList(),
    val steps: List<ReportStep> = emptyList(),
)

/** Plans the import of an entity into [plan]; [manifest] is changed here and written by the caller. */
internal class Imports(
    private val plan: FilePlan,
    private val root: Path,
    private val module: ModuleNames,
    private val manifest: ObjectNode,
) {
    private val mapper = JsonMapper.builder().build()
    private val nodes = JsonNodeFactory.instance

    // A file as this command leaves it: what it plans, else what is there.
    private fun raw(path: String): String? {
        val bytes = plan.planned(path) ?: root.resolve(path).takeIf(Files::isRegularFile)?.let(Files::readAllBytes)
        return bytes?.toString(Charsets.UTF_8)
    }

    // With plain line ends, whatever the file has.
    private fun read(path: String): String? = raw(path)?.replace("\r\n", "\n")

    /**
     * [own] is the entity as the generated test makes a row of it. [definition] is the entity's definition that the
     * caller is about to write; without it the definition file is changed.
     */
    @Suppress("ReturnCount")
    fun add(
        entity: String,
        definition: ObjectNode? = null,
        own: () -> ReferredEntity,
    ): AddedImport {
        val reader = ImportReader(module, manifest, ::read)
        val read = reader.shape(entity)
        val shape = read.shape ?: return AddedImport(problem = read.problem)
        val code = ImportCode(module, shape, ApiRoute.of(manifest, entity, shape.plural).variable)
        val api = reader.source("api", "${entity}Import")
        val declared = manifest["entities"]?.firstOrNull { it["name"]?.asString() == entity } as? ObjectNode
        // The manifest declares an import that is not in the generated file: it is written by hand elsewhere, or that file was
        // removed. Writing a second one could map the path twice, so the person decides.
        if (declared?.get("import")?.asBoolean() == true && read(api) == null) {
            val why =
                "the manifest says that $entity has an import, but not in $api: it is left as it is; to have it generated, " +
                    "remove \"import\": true from the entity in module.json and repeat"
            return AddedImport(steps = listOf(ReportStep("check", "the import of $entity", "skipped", why)))
        }
        if (!shape.validates) addValidate(reader.source("application", shape.plural))
        plan.add(api, code.api().toByteArray())
        if (shape.hasQueries) plan.add(reader.source("infrastructure", "${entity}ImportQueries"), code.queries().toByteArray())
        addTest(shape, own())
        declare(shape, declared!!)
        if (definition != null) mark(definition, shape) else markFile(shape)
        return AddedImport(written = true, next = next(shape))
    }

    private fun addValidate(path: String) {
        val text = read(path)!!
        val at = text.lastIndexOf("\n", text.indexOf("private fun newRow(")) + 1
        val changed = text.substring(0, at) + VALIDATE_CREATE + text.substring(at)
        plan.edit(
            path,
            // A file with Windows line ends keeps them.
            (if ("\r\n" in raw(path)!!) changed.replace("\n", "\r\n") else changed).toByteArray(),
            "validateCreate, which checks a row without writing it",
        )
    }

    private fun declare(
        shape: ImportShape,
        declared: ObjectNode,
    ) {
        val group = "${module.pascal}.${shape.plural}"
        declared.put("import", true)
        val permissions = manifest.withArray("permissions")
        if (permissions.none { it["name"]?.asString() == "$group.Import" }) {
            val permission =
                nodes
                    .objectNode()
                    .put("name", "$group.Import")
                    .put("displayName", "Import ${shape.plural}")
            if (permissions.any { it["name"]?.asString() == group }) permission.put("parent", group)
            permissions.add(permission)
        }
        val operations = manifest.withArray("operations")
        val operationId = "${shape.operationPrefix}Import"
        if (operations.none { it["operationId"]?.asString() == operationId }) {
            operations.add(
                nodes
                    .objectNode()
                    .put("operationId", operationId)
                    .put("method", "POST")
                    .put("path", "${shape.path}/actions/import")
                    .put("permission", "$group.Import")
                    .put("entity", shape.entity),
            )
        }
    }

    // The definition of the web project says that the list gets an import, and which field its rows are told apart by.
    private fun mark(
        definition: ObjectNode,
        shape: ImportShape,
    ) {
        definition.put("import", true)
        val key = shape.key?.field?.name
        if (key != null && definition["fields"]?.any { it["name"]?.asString() == key } == true) definition.put("importKey", key)
    }

    private fun markFile(shape: ImportShape) {
        val path = EntityDefinitions.path(module, shape.entity)
        val definition = read(path)?.let { runCatching { mapper.readTree(it) }.getOrNull() } as? ObjectNode ?: return
        if (definition["import"]?.asBoolean() == true) return
        mark(definition, shape)
        plan.edit(path, EntityDefinitions.text(definition), "the list's Import from Excel")
    }

    private fun addTest(
        shape: ImportShape,
        own: ReferredEntity,
    ) {
        val tests = ReferenceTests(own, module.pkg, create = true) { DefinitionReader.referred(module, manifest, it) }
        val owned = own.owned == EntityField.OWNED_DEPARTMENT
        val named = shape.named.mapNotNull { link -> namedTest(shape, own, link, tests) }
        // A row names its department where the import can, else it gives the id as a create does.
        val namesDepartment = owned && shape.departmentWriteAll != null
        val row =
            listOfNotNull(tests.body(own.fields, shape.key?.field?.name).ifEmpty { null }) +
                listOfNotNull(
                    "\"departmentId\" to department".takeIf { owned && !namesDepartment },
                    "\"department\" to namedDepartment()".takeIf { namesDepartment },
                )
        val values =
            module.values() + tests.values() +
                mapOf(
                    "Entity" to shape.entity,
                    "Plural" to shape.plural,
                    "pluralWords" to EntityNames.words(shape.plural).joinToString(" "),
                    "path" to shape.path.removePrefix("/api/v1/"),
                    "TestRow" to row.joinToString(", "),
                    "NamedHelpers" to named.joinToString("\n\n") { it.first },
                    "NamedTests" to named.joinToString("\n\n") { it.second },
                )
        val flags =
            tests.flags() + Isolation.flags(Isolation.seeded(module.app), EntityOperations()) +
                setOfNotNull(
                    "Key".takeIf { shape.key != null },
                    "Named".takeIf { named.isNotEmpty() },
                    "OwnedDepartment".takeIf { owned },
                    "NamesDepartment".takeIf { namesDepartment },
                )
        val engine = TemplateEngine(values, flags)
        Templates.index("import").forEach { template ->
            plan.add(
                engine.render(template).removeSuffix(".tmpl"),
                engine
                    .render(String(Templates.resource("${Templates.ROOT}/import/$template"), Charsets.UTF_8))
                    .toByteArray(),
                // A person may write more into the test: a repeat keeps it.
                whenMissing = true,
            )
        }
    }

    /**
     * For a link that a row may name by a text: a helper that makes a record with a text of its own and returns the text,
     * and the test that imports a row with it, in other letters' case. Null where no new text can be made up.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun namedTest(
        shape: ImportShape,
        own: ReferredEntity,
        link: ImportLink,
        tests: ReferenceTests,
    ): Pair<String, String>? {
        if (own.fields.none { it.name == link.property && it.reference == link.target }) return null
        val name = link.name!!
        val target = if (link.self) own else DefinitionReader.referred(module, manifest, link.target)
        val property = if (name.kind == ImportNameKind.LOOKUP) "code" else name.property
        val field = target.fields.firstOrNull { it.name == property } ?: return null
        if (field.values.isNotEmpty() || field.reference != null) return null
        val value =
            when {
                field.type == FieldType.STRING && field.length < SHORTEST_TEXT -> return null
                field.type == FieldType.STRING || field.type == FieldType.GUID -> uniqueSample(field)
                field.type == FieldType.INT || field.type == FieldType.LONG -> uniqueSample(field)
                else -> return null
            }
        val helper = "named" + link.text.replaceFirstChar { it.uppercase(Locale.ROOT) }
        val others = tests.body(target.fields.filter { it.name != property }, target.key.takeIf { it != property })
        val number = field.type == FieldType.INT || field.type == FieldType.LONG
        val body = listOf(others, "\"$property\" to " + if (number) "value" else "text").filter { it.isNotEmpty() }.joinToString(", ")
        val variable = target.plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
        val words = EntityNames.words(link.target).joinToString(" ")
        val code =
            """
            |        // The text of a new $words, by which a row can name it.
            |        private fun $helper(): String {
            |            ${if (number) "val value = $value\n            val text = value.toString()" else "val text = $value"}
            |            val body = mapOf<String, Any?>($body)
            |            TenantContext.inTenant(UUID.fromString(DevTokens.TENANT)) { ${tests.createCall(variable, target)} }
            |            return text
            |        }
            """.trimMargin()
        val named = "row() - \"${link.property}\" + (\"${link.text}\" to $helper().uppercase())"
        val test =
            """
            |        @Test
            |        fun `a row names the $words of its ${ImportReader.words(link.text)} by a text`() {
            |            val row = $named
            |            assertCounts(import(false, row), wouldCreate = null, created = 1, skipped = 0)
            |        }
            """.trimMargin()
        return code to test
    }

    private fun next(shape: ImportShape): List<String> {
        val group = "${module.pascal}.${shape.plural}"
        val named =
            shape.named.map { link ->
                val name = link.name!!
                val by =
                    if (name.kind == ImportNameKind.LOOKUP) {
                        "code or name"
                    } else {
                        (if (name.kind == ImportNameKind.KEY) "key, " else "") + ImportReader.words(name.property)
                    }
                "a row names the ${link.target} of ${link.property} by \"${link.text}\": its $by"
            }
        val department =
            listOfNotNull(
                "a row names the department of departmentId by \"department\": its name, among the departments the caller may name"
                    .takeIf { shape.departmentWriteAll != null },
            )
        return listOf(
            "./gradlew build    (the generated import test runs on a real database)",
            "POST ${shape.path}/actions/import with {\"dryRun\":true,\"rows\":[...]} checks rows and \"dryRun\":false creates them; " +
                "it takes $group.Import and $group.Create",
            "grant $group.Import to the roles that need it",
        ) + named + department + shape.notes +
            listOfNotNull(
                "when a create of ${shape.entity} does something that the unit of work cannot undo (a call to another service), " +
                    "take the import out again: a check of an import rolls back the database only",
            )
    }

    private companion object {
        const val SHORTEST_TEXT = 8
    }
}
