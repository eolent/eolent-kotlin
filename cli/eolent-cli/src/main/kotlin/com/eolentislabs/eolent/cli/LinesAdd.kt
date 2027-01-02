package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/** The computed sum of `--total name=a*b`: the property of the record, and the two fields of a line. */
internal data class LineTotal(
    val name: String,
    val first: EntityField,
    val second: EntityField,
)

/** What `--lines-of` knows of the record that gets lines, and of the lines. */
internal data class LinesShape(
    val module: ModuleNames,
    val manifest: ObjectNode,
    val parent: String,
    val parentPlural: String,
    val parentRoute: ApiRoute,
    val line: String,
    val plural: String,
    val route: ApiRoute,
    val fields: List<EntityField>,
    val total: LineTotal?,
) {
    /** The fields a request names. */
    val client: List<EntityField> = fields.filter { !it.server }
    val references: List<String> = fields.mapNotNull { it.reference }.distinct()

    val domain: Path get() = source("domain", "$parent.kt")
    val useCases: Path get() = source("application", "$parentPlural.kt")
    val store: Path get() = source("infrastructure", "Jpa${parent}Store.kt")
    val controller: Path get() = source("api", "${parentPlural}Controller.kt")

    fun source(
        layer: String,
        file: String,
    ): Path =
        module.app.root.resolve(
            "modules/${module.kebab}/${module.kebab}-$layer/src/main/kotlin/${module.pkg.replace('.', '/')}/$layer/$file",
        )

    fun table(entity: String): String = (EntityNames.words(module.pascal) + EntityNames.words(entity)).joinToString("_")
}

/**
 * `eolent entity add <Line> --module <Module> --lines-of <Record> [--total name=a*b]` (hub spec/lines.md): the lines of a
 * record that exists. It writes the files of the lines (the `lines` templates) and edits the record's own files
 * ([LineEdits]); every edit is made before anything is written, so a record whose code was changed by hand is refused.
 */
@Suppress("TooManyFunctions")
internal class LinesAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    private val plan = FilePlan(workingDirectory, args.dryRun)
    private val mapper = JsonMapper.builder().build()

    fun run(): Report {
        val (shape, problem) = shape()
        if (problem != null) return failed(problem)
        val found = shape!!
        // A second run finds the lines: the files must be what it would write, and the record's files stay as they are.
        val repeat = Files.exists(found.source("application", "${found.parent}Lines.kt"))
        if (!repeat) {
            val edits =
                try {
                    edits(found)
                } catch (stopped: IllegalStateException) {
                    return failed(stopped.message!!)
                }
            edits.forEach { (path, text) ->
                plan.change(workingDirectory.relativize(path).toString(), text.toByteArray(), "the lines of ${found.parent}")
            }
            manifest(found)
            definition(found)
            guide(found)
        }
        templates(found, repeat)
        plan.commit(COMMAND)?.let { return it }
        return screens(found)
    }

    // What the command is asked to do, or why it cannot: nothing is written before every check passed.
    @Suppress("ReturnCount", "LongMethod", "CyclomaticComplexMethod")
    private fun shape(): Pair<LinesShape?, String?> {
        NOT_FOR_LINES.firstOrNull { (name, _) -> args.option(name) != null || args.flag(name) }?.let { (name, why) ->
            return null to "--$name does not fit --lines-of: $why"
        }
        val name =
            args.positional.getOrNull(2) ?: return null to "give the entity: eolent entity add <Line> --module <Module> --lines-of <Record>"
        val plural = args.option("plural") ?: "${name}s"
        if (!name.matches(PASCAL) || !plural.matches(PASCAL)) return null to "the entity and --plural are PascalCase words"
        val given = args.option("lines-of") ?: return null to "--lines-of names the record the lines belong to (--lines-of Order)"
        val moduleName = args.option("module") ?: return null to "give the module: --module <Module>"
        val app = Application.at(workingDirectory) ?: return null to Application.NOT_AN_APPLICATION
        val module = ModuleNames(moduleName, app)
        val manifest =
            Manifests.read(module.manifest)
                ?: return null to "there is no module ${module.pascal}: eolent module add ${module.pascal} first"
        val parts = given.split('.')
        if (parts.size > 1 && parts.first() != module.pascal) {
            return null to "--lines-of $given: the lines and their record are in one module, and this is ${module.pascal}"
        }
        val parent = parts.last()
        if (!parent.matches(PASCAL) || parent == name) return null to "--lines-of names another entity of the module"
        val (parsed, _, fieldProblem) = EntityKeys.read(EntityField.parseAll(args.options("field")), args, false)
        if (fieldProblem != null) return null to fieldProblem
        fieldsProblem(name, parent, parsed)?.let { return null to it }
        val (total, totalProblem) = total(parsed)
        if (totalProblem != null) return null to totalProblem
        if (!Manifests.hasEntity(manifest, parent)) {
            return null to "the module ${module.pascal} has no entity $parent: the record comes first (eolent entity add $parent)"
        }
        entitiesProblem(manifest, module, parent, name)?.let { return null to it }
        val parentPlural = EntityDefinitions.pluralOf(manifest, parent)
        val shape =
            LinesShape(
                module,
                manifest,
                parent,
                parentPlural,
                ApiRoute.of(manifest, parent, parentPlural),
                name,
                plural,
                ApiRoute.of(manifest, name, plural),
                parsed,
                total,
            )
        return recordProblem(shape)?.let { null to it } ?: (shape to null)
    }

    private fun fieldsProblem(
        line: String,
        parent: String,
        fields: List<EntityField>,
    ): String? {
        if (fields.all { it.server }) return "every field is server, so a line could say nothing: give at least one field a client writes"
        val reserved = listOf("position", "${parent.replaceFirstChar { it.lowercase(Locale.ROOT) }}Id", "recordId", line)
        return fields.firstNotNullOfOrNull { field ->
            when {
                field.type == FieldType.SECRET -> {
                    "${field.name} is a secret: lines have none (a line is sent whole at every save)"
                }

                field.long -> {
                    "${field.name} is a long text: a list never carries one, and lines are listed; give it a length"
                }

                field.group != null -> {
                    "${field.name} has group=, which names a section of a record's screens; lines have none"
                }

                field.reference == line || field.reference == parent -> {
                    "${field.name} is ref=${field.reference}: a line has its $parent already, and lines do not refer to each other"
                }

                reserved.any { it.equals(field.name, ignoreCase = true) } -> {
                    "\"${field.name}\" is a name the line has already; choose another name"
                }

                else -> {
                    null
                }
            }
        }
    }

    private fun total(fields: List<EntityField>): Pair<LineTotal?, String?> {
        val text = args.option("total") ?: return null to null
        val match =
            TOTAL.matchEntire(text)
                ?: return null to
                    "--total is name=a*b, the sum over the lines of the product of two of their fields (--total total=quantity*unitPrice)"
        val name = match.groupValues[1].replaceFirstChar { it.lowercase(Locale.ROOT) }
        if (name.lowercase(Locale.ROOT) in
            TAKEN_TOTALS
        ) {
            return null to "--total $text: \"$name\" is a name the record has for something else"
        }
        val factors =
            match.groupValues.drop(2).map { factor ->
                fields.firstOrNull { it.name.equals(factor, ignoreCase = true) && it.type in NUMBERS && it.required && !it.server }
                    ?: return null to
                        "--total $text: $factor must be a required int, long or decimal field of the lines that a client writes"
            }
        if (fields.any { it.name.equals("amount", ignoreCase = true) }) {
            return null to "with --total every line has a property amount, which the server computes: remove the --field amount"
        }
        return LineTotal(name, factors[0], factors[1]) to null
    }

    private fun entitiesProblem(
        manifest: ObjectNode,
        module: ModuleNames,
        parent: String,
        line: String,
    ): String? {
        val entities = manifest["entities"]?.toList().orEmpty()

        fun of(entity: tools.jackson.databind.JsonNode) = entity["linesOf"]?.asString()?.substringAfterLast('.')
        val record = entities.first { it["name"].asString() == parent }
        val other = entities.firstOrNull { of(it) == parent && it["name"].asString() != line }
        val existing = entities.firstOrNull { it["name"].asString() == line }
        return when {
            of(record) != null -> {
                "$parent is the lines of ${of(record)}: lines have no lines of their own"
            }

            other != null -> {
                "$parent has lines already (${other["name"].asString()}): a record has one kind of lines"
            }

            existing != null && of(existing) != parent -> {
                "$line is an entity with operations of its own, and lines are written only through their record: add the lines " +
                    "under another name"
            }

            DefinitionReader.isLookup(module, parent) -> {
                "$parent is a lookup (a list a tenant manages): lines belong to a record"
            }

            else -> {
                null
            }
        }
    }

    // The record's files, its operations, what --ui needs, and the names the lines take in it.
    @Suppress("ReturnCount")
    private fun recordProblem(shape: LinesShape): String? {
        val parent = shape.parent
        val missing = listOf(shape.domain, shape.useCases, shape.store, shape.controller).firstOrNull { !Files.isRegularFile(it) }
        if (missing != null) return "$parent is not an entity as entity add writes it (${workingDirectory.relativize(missing)} is missing)"
        val prefix = EntityNames.camel(shape.module.kebab) + shape.parentPlural
        val operations =
            shape.manifest["operations"]
                ?.values()
                ?.map { it["operationId"].asString() }
                .orEmpty()
        if ("${prefix}Create" !in operations || "${prefix}Update" !in operations) {
            return "$parent has no create or no update operation: lines are saved through them"
        }
        if (shape.route.path ==
            shape.parentRoute.path
        ) {
            return "--plural ${shape.plural} gives the lines the path of $parent; choose another"
        }
        val domain = Files.readString(shape.domain)
        val repeat = Files.exists(shape.source("application", "${parent}Lines.kt"))
        val taken = listOfNotNull("lines", shape.total?.name).firstOrNull { Regex("""\bval $it:""").containsMatchIn(domain) }
        if (!repeat && taken != null) return "$parent has a property $taken already, which the lines need"
        shape.references.firstOrNull { !Manifests.hasEntity(shape.manifest, it) }?.let {
            return "a field is ref=$it, and the module ${shape.module.pascal} has no entity $it: add it first"
        }
        val longest = "ix_${shape.table(shape.line)}_${LineEdits.column(shape.parentRoute.variable + "Id")}"
        if (longest.length > MAX_INDEX_NAME) return "the index $longest would be longer than $MAX_INDEX_NAME characters: use shorter names"
        return if (args.flag("ui")) uiProblem(shape) else null
    }

    private fun uiProblem(shape: LinesShape): String? {
        val app = shape.module.app
        return when {
            !Files.isRegularFile(app.root.resolve(WebCommand.WEB).resolve("package.json")) -> {
                "--ui writes the screens into the web project, and there is none in ${WebCommand.WEB}/: eolent web add first"
            }

            !Files.isRegularFile(app.root.resolve(EntityDefinitions.path(shape.module, shape.parent))) -> {
                "--ui writes the screens of ${shape.parent} from its definition, ${EntityDefinitions.path(shape.module, shape.parent)}, " +
                    "which does not exist: run eolent entity add of ${shape.parent} again to write one, then this command"
            }

            else -> {
                tool.linesProblem() ?: if (args.dryRun) null else tool.nodeProblem(app.root)
            }
        }
    }

    // The record's four files with their edits.
    private fun edits(shape: LinesShape): List<Pair<Path, String>> {
        val edits = lineEdits(shape)
        val actions =
            Files.list(shape.controller.parent).use { files ->
                files.filter { it != shape.controller }.sorted().toList()
            }
        val answering = actions.mapNotNull { file -> edited(shape, file) { edits.actionController(it, shape.parentRoute.path) } }
        return answering +
            listOfNotNull(
                edited(shape, shape.domain, edits::domain),
                edited(shape, shape.store, edits::row),
                edited(shape, shape.useCases, edits::useCases),
                edited(shape, shape.controller, edits::controller),
            )
    }

    // The edit looks for the text that entity add wrote, with its line ends or with those of a Windows checkout, which stay.
    private fun edited(
        shape: LinesShape,
        file: Path,
        edit: (String) -> String?,
    ): Pair<Path, String>? {
        val text = Files.readString(file)
        val result = edit(text.replace("\r\n", "\n"))?.replace(LineEdits.PACKAGE_MARK, shape.module.pkg) ?: return null
        return file to if ("\r\n" in text) result.replace("\n", "\r\n") else result
    }

    private fun lineEdits(shape: LinesShape) =
        LineEdits(
            shape.parent,
            shape.parentPlural,
            shape.parentRoute.variable,
            shape.total?.name,
            EntityNames.words(shape.parent).joinToString(" "),
        )

    private fun manifest(shape: LinesShape) {
        val manifest = shape.manifest
        val module = shape.module
        val entities = manifest.withArray("entities")
        val nodes = mapper.nodeFactory
        if (entities.none { it["name"].asString() == shape.line }) {
            entities.add(nodes.objectNode().put("name", shape.line).put("linesOf", "${module.pascal}.${shape.parent}"))
        }
        val read = "${module.pascal}.${shape.parentPlural}.Read"
        val kebab = EntityNames.camel(module.kebab)
        listOf(
            listOf("$kebab${shape.parentPlural}Preview", "POST", "${shape.parentRoute.collection}/actions/preview", shape.parent),
            listOf("$kebab${shape.plural}List", "GET", shape.route.collection, shape.line),
        ).forEach { (id, method, path, entity) ->
            val operations = manifest.withArray("operations")
            if (operations.none { it["operationId"].asString() == id }) {
                operations.add(
                    nodes
                        .objectNode()
                        .put("operationId", id)
                        .put("method", method)
                        .put("path", path)
                        .put("permission", read)
                        .put("entity", entity),
                )
            }
        }
        plan.change(
            workingDirectory.relativize(module.manifest).toString(),
            Manifests.text(manifest),
            "the lines ${shape.line} and their operations",
        )
    }

    // The record's definition says what its lines are, for its screens.
    private fun definition(shape: LinesShape) {
        val path = EntityDefinitions.path(shape.module, shape.parent)
        val file = workingDirectory.resolve(path)
        val definition = runCatching { mapper.readTree(Files.readString(file)) }.getOrNull() as? ObjectNode
        if (definition == null) {
            plan.steps +=
                ReportStep("edit", path, "skipped", "the definition of ${shape.parent} does not exist, so its screens have no lines")
            return
        }
        if (definition.has("lines")) return
        val before = definition.deepCopy()
        val code = EntityCode(shape.line, shape.fields, shape.route)
        val (own, problem) =
            EntityDefinitions.of(
                shape.module,
                shape.manifest,
                shape.line,
                shape.plural,
                code,
                shape.fields,
                EntityOperations.of(args),
                strict = false,
                mutableListOf(),
            )
        check(problem == null) { problem.orEmpty() }
        val lines =
            definition
                .putObject("lines")
                .put("entity", shape.line)
                .put("plural", shape.plural)
                .put("apiPath", shape.route.path)
                .put("parentProperty", "${shape.parentRoute.variable}Id")
                .put("operationPrefix", EntityNames.camel(shape.module.kebab) + shape.plural)
        lines.set("fields", own!!["fields"])
        lines.set("references", own["references"])
        computed(lines, "computed", shape.total?.let { "amount" })
        computed(lines, "totals", shape.total?.name)
        plan.change(path, EntityDefinitions.text(definition), "the lines of ${shape.parent} in its definition")
        Histories.lines(plan, workingDirectory, shape, before, definition)
    }

    private fun computed(
        lines: ObjectNode,
        name: String,
        property: String?,
    ) {
        val array = lines.putArray(name)
        property?.let { array.addObject().put("name", it).put("type", "decimal") }
    }

    // The line of the module's guide.
    private fun guide(shape: LinesShape) {
        val line =
            "- `${shape.line}` is the lines of `${shape.parent}` (hub spec/lines.md): saved whole through the create and change " +
                "of `${shape.parent}` (`${shape.parent}Lines`), never on its own."
        EntityKeys.noteGuide(plan, workingDirectory, shape.module, line, "the lines of ${shape.parent}")
    }

    private fun templates(
        shape: LinesShape,
        repeat: Boolean,
    ) {
        val engine = TemplateEngine(values(shape), flags(shape))
        val before = plan.steps.size
        // Lines that an earlier release wrote have no loading operation: a repeat adds it, and keeps every file that is
        // there, also one that was changed by hand since.
        val adding = repeat && !Files.exists(shape.source("application", "${shape.line}Loading.kt"))
        Templates.index("lines").forEach { path ->
            // Without a total there is nothing to compute, and a repeat finds the controller as it left it.
            if (shape.total == null && path.endsWith("Totals.kt.tmpl")) return@forEach
            val target = engine.render(path).removeSuffix(".tmpl")
            if (adding && Files.exists(workingDirectory.resolve(target))) return@forEach
            plan.add(
                target,
                engine.render(String(Templates.resource("${Templates.ROOT}/lines/$path"), Charsets.UTF_8)).toByteArray(),
            )
        }
        check(plan.steps.size > before || repeat)
    }

    private fun flags(shape: LinesShape): Set<String> {
        val record = record(shape)
        val tests = tests(shape, record)
        return setOfNotNull(
            "Total".takeIf { shape.total != null },
            "References".takeIf { shape.references.isNotEmpty() },
            "Json".takeIf { shape.fields.any { it.type == FieldType.JSON } },
            "Soft".takeIf { soft(shape) },
            "Delete".takeIf { deletes(shape) },
            "PlainParent".takeIf { !answersOwnClass(shape) },
            "OwnedDepartment".takeIf { record.owned == EntityField.OWNED_DEPARTMENT },
        ) + tests.flags().intersect(setOf("UseCases", "Helpers"))
    }

    private fun soft(shape: LinesShape) =
        shape.manifest["entities"].first { it["name"].asString() == shape.parent }["softDelete"]?.asBoolean() == true

    private fun deletes(shape: LinesShape) =
        shape.manifest["operations"].any {
            it["operationId"].asString() == EntityNames.camel(shape.module.kebab) + shape.parentPlural + "Delete"
        }

    // The record's API answers with a class of its own (an entity with secrets).
    private fun answersOwnClass(shape: LinesShape) = "data class ${shape.parent}(\n" in current(shape.controller)

    private fun current(path: Path): String =
        (plan.planned(workingDirectory.relativize(path).toString())?.let { String(it, Charsets.UTF_8) } ?: Files.readString(path))
            .replace("\r\n", "\n")

    private fun record(shape: LinesShape): ReferredEntity = DefinitionReader.referred(shape.module, shape.manifest, shape.parent)

    // The rows the generated test makes for the references of the record and of its lines.
    private fun tests(
        shape: LinesShape,
        record: ReferredEntity,
    ): ReferenceTests {
        val referring = shape.client.filter { it.reference != null }.map { it.copy(required = true) }
        val own = record.copy(fields = record.fields + referring)
        return ReferenceTests(own, shape.module.pkg, create = true) { DefinitionReader.referred(shape.module, shape.manifest, it) }
    }

    private fun values(shape: LinesShape): Map<String, String> {
        val record = record(shape)
        val department = if (record.owned == EntityField.OWNED_DEPARTMENT) ", \"departmentId\" to department" else ""
        return names(shape) + fieldValues(shape) + columnValues(shape) + totalValues(shape) + answerValues(shape) +
            loadValues(shape) + testValues(shape, record, tests(shape, record), department)
    }

    private fun words(name: String): String = EntityNames.words(name).joinToString(" ")

    private fun names(shape: LinesShape): Map<String, String> {
        val kebab = EntityNames.camel(shape.module.kebab)
        val table = shape.table(shape.line)
        return mapOf(
            "Package" to shape.module.pkg,
            "PackagePath" to shape.module.pkg.replace('.', '/'),
            "AppName" to shape.module.app.name,
            "AppPackage" to shape.module.app.pkg,
            "AppPackagePath" to
                shape.module.app.pkg
                    .replace('.', '/'),
            "module" to shape.module.kebab,
            "moduleName" to shape.module.kebab,
            "Line" to shape.line,
            "line" to shape.route.variable,
            "Parent" to shape.parent,
            "parent" to shape.parentRoute.variable,
            "Parents" to shape.parentPlural,
            "parents" to shape.parentPlural.replaceFirstChar { it.lowercase(Locale.ROOT) },
            "parentWords" to words(shape.parent),
            "parentPluralWords" to words(shape.parentPlural),
            "path" to shape.parentRoute.path,
            "linePath" to shape.route.path,
            "operationPrefix" to kebab + shape.parentPlural,
            "lineOperationPrefix" to kebab + shape.plural,
            "table" to table,
            "parentTable" to shape.table(shape.parent),
            "parentColumn" to LineEdits.column("${shape.parentRoute.variable}Id"),
            "MigrationVersion" to Migrations.version(workingDirectory, table).toString(),
        )
    }

    // The class, the row and the columns of a line.
    private fun columnValues(shape: LinesShape): Map<String, String> {
        val code = EntityCode(shape.line, shape.fields, shape.route).values()
        val variable = shape.route.variable
        val table = shape.table(shape.line)
        val total = shape.total
        val references = shape.fields.filter { it.reference != null }
        return mapOf(
            "DomainProperties" to code.getValue("DomainProperties"),
            "DomainConstants" to code.getValue("DomainConstants"),
            "RowColumns" to code.getValue("RowColumns"),
            "PostgresColumns" to code.getValue("PostgresColumns").removeSuffix(if (total == null) "," else ""),
            "MysqlColumns" to code.getValue("MysqlColumns"),
            "RowFields" to code.getValue("RowFields"),
            "AuditPuts" to code.getValue("AuditPuts") + if (total == null) "" else "\n            .put(\"amount\", $variable.amount)",
            "NewRowArguments" to shape.fields.joinToString { "line.${it.name}" },
            "RowUpdates" to shape.fields.joinToString("\n") { "        ${it.name} = $variable.${it.name}" },
            "ReferenceIndexes" to
                references.joinToString("") { "create index ix_${table}_${it.column} on $table (tenant_id, ${it.column});\n" },
            "MysqlReferenceIndexes" to references.joinToString("") { "    index ix_${table}_${it.column} (tenant_id, ${it.column}),\n" },
            "StorePortReferences" to
                shape.references.joinToString("") {
                    "\n    /** Whether a ${words(it)} with this id exists in the current tenant. */\n    fun exists$it(id: UUID): Boolean\n"
                },
            "StoreReferences" to
                shape.references.joinToString("") {
                    "\n    override fun exists$it(id: UUID): Boolean = em.find(${it}Row::class.java, id) != null\n"
                },
        )
    }

    private fun totalValues(shape: LinesShape): Map<String, String> {
        val total = shape.total
        return mapOf(
            "total" to total?.name.orEmpty(),
            "totalColumn" to total?.let { LineEdits.column(it.name) }.orEmpty(),
            "First" to total?.first?.name.orEmpty(),
            "Second" to total?.second?.name.orEmpty(),
            "FirstRead" to total?.let { number(shape, it.first) }.orEmpty(),
            "SecondRead" to total?.let { number(shape, it.second) }.orEmpty(),
        )
    }

    // What the API answers, and the audit of a delete.
    private fun answerValues(shape: LinesShape): Map<String, String> {
        val source = answerProperties(shape)
        val total = shape.total
        val amount = if (total == null) "" else ", it.amount"
        val lineProperties =
            shape.fields.map { "    val ${it.name}: ${it.kotlinType}," } + listOfNotNull(total?.let { "    val amount: BigDecimal," })
        val types =
            source.map { it.second } + shape.fields.map { it.kotlinType } + listOfNotNull(total?.let { "BigDecimal" })
        return mapOf(
            "LineProperties" to lineProperties.joinToString("\n"),
            "LineArguments" to shape.fields.joinToString { "it.${it.name}" } + amount,
            "DeleteAudit" to deleteAudit(shape),
            "DocumentProperties" to source.joinToString("\n") { "    val ${it.first}: ${it.second}," },
            "DocumentArguments" to source.joinToString("\n") { "        ${it.first} = ${it.first}," },
            "TypeImports" to typeImports(types),
        )
    }

    private fun testValues(
        shape: LinesShape,
        record: ReferredEntity,
        tests: ReferenceTests,
        department: String,
    ): Map<String, String> {
        val total = shape.total
        val values = tests.values()
        val sample = { field: EntityField -> if (field.reference != null) "new${field.reference}()" else testSample(field) }
        val expected =
            total?.let {
                val first = BigDecimal(testSample(it.first).trim('"'))
                (first * BigDecimal(testSample(it.second).trim('"')) * BigDecimal(2)).toPlainString()
            }
        return mapOf(
            "TestImports" to values.getValue("TestImports"),
            "TestInjections" to values.getValue("TestInjections"),
            "TestHelpers" to values.getValue("TestHelpers"),
            "TestCreateBody" to tests.body(record.fields, record.key) + department,
            "LineSample" to shape.client.joinToString { "\"${it.name}\" to ${sample(it)}" },
            "FirstField" to shape.client.first().name,
            "ExpectedTotal" to expected.orEmpty(),
        )
    }

    // A number of a line as the computation reads it; a value that is not there or cannot be read is null.
    private fun number(
        shape: LinesShape,
        field: EntityField,
    ): String {
        val read = EntityCode(shape.line, shape.fields, shape.route).read(field.copy(required = false), "line")
        return if (field.type == FieldType.DECIMAL) read else "$read?.toBigDecimal()"
    }

    // The reading of each field of a line, and the arguments of the line that is made of them.
    private fun fieldValues(shape: LinesShape): Map<String, String> {
        val code = EntityCode(shape.line, shape.fields, shape.route)
        val reads =
            shape.fields.map { field ->
                val name = "${field.name}Value"
                if (field.server) {
                    "        val $name = if (before != null) before.${field.name} else ${KeyCode.serverStart(field)}"
                } else {
                    "        val $name = field(index, errors) { ${code.read(field, "line", create = true)} }"
                }
            }
        val checks =
            shape.client.filter { it.reference != null }.map { field ->
                "        field(index, errors) {\n" +
                    "            ${field.name}Value?.let { if (!store.exists${field.reference}(it)) Fields.invalid(\"${field.name}\") }\n" +
                    "        }"
            }
        val arguments =
            shape.fields.map { field ->
                val required = field.required && !field.server
                "            ${field.name} = ${field.name}Value${if (required) "!!" else ""},"
            }
        return mapOf(
            "FieldReads" to (reads + checks).joinToString("\n"),
            "FieldArguments" to arguments.joinToString("\n"),
        )
    }

    // The request of the loading operation and how it is read: every field, the server ones too, as a save reads them.
    private fun loadValues(shape: LinesShape): Map<String, String> {
        val code = EntityCode(shape.line, shape.fields, shape.route)
        val properties =
            shape.fields.joinToString("\n") { field ->
                // Null leaves a default, or what a server field starts at, to the module.
                val nullable = !field.required || field.server || field.default != null
                val notes =
                    listOfNotNull(
                        field.reference?.let { "    // ref $it\n" },
                        "    // one of ${field.values.joinToString("|")}\n".takeIf { field.values.isNotEmpty() },
                    ).joinToString("")
                "$notes    val ${field.name}: ${field.type.kotlin}${if (nullable) "?" else ""},"
            }
        val values =
            shape.fields.joinToString { field ->
                val text = field.type == FieldType.DATE || field.type == FieldType.DATETIME || field.type == FieldType.GUID
                val nullable = !field.required || field.server || field.default != null
                val value = if (!text) "load.${field.name}" else "load.${field.name}${if (nullable) "?" else ""}.toString()"
                "\"${field.name}\" to $value"
            }
        val reads =
            shape.fields.joinToString("\n") { field ->
                if (field.server) {
                    val sent = code.read(field.copy(required = false, default = null), "line")
                    val start = KeyCode.serverStart(field)
                    val otherwise = if (start == "null") "before?.${field.name}" else "before?.${field.name} ?: $start"
                    "        val ${field.name}Value = $sent ?: $otherwise"
                } else {
                    "        val ${field.name}Value = ${code.read(field, "line", create = true)}"
                }
            }
        val checks =
            shape.fields.filter { it.reference != null }.joinToString("\n") { field ->
                val value = "${shape.route.variable}.${field.name}"
                if (field.required) {
                    "        if (!store.exists${field.reference}($value)) Fields.invalid(\"${field.name}\")"
                } else {
                    "        $value?.let { if (!store.exists${field.reference}(it)) Fields.invalid(\"${field.name}\") }"
                }
            }
        val number = { field: EntityField? ->
            field?.let { if (it.type == FieldType.DECIMAL) "it.${it.name}" else "it.${it.name}.toBigDecimal()" }.orEmpty()
        }
        return mapOf(
            "LoadProperties" to properties,
            "LoadValues" to values,
            "LoadReads" to reads,
            "LoadArguments" to shape.fields.joinToString("\n") { "            ${it.name} = ${it.name}Value," },
            "LoadReferenceChecks" to checks,
            "LoadFirst" to number(shape.total?.first),
            "LoadSecond" to number(shape.total?.second),
        )
    }

    private fun deleteAudit(shape: LinesShape): String {
        val line = "audit(before.id, store.of(before.id), emptyList(), outbox)\n"
        return if (soft(shape)) "                if (!keepsDeleted()) $line" else "                $line"
    }

    // The properties of what the record's API answers, from the class as it is after the edits.
    private fun answerProperties(shape: LinesShape): List<Pair<String, String>> {
        val text = current(if (answersOwnClass(shape)) shape.controller else shape.domain)
        val declared = text.substringAfter("data class ${shape.parent}(\n").substringBefore("\n)")
        return Regex("""^ {4}val (\w+): ([^=\n]+?)(?: = [^\n]+?)?,$""", RegexOption.MULTILINE)
            .findAll(declared)
            .map { it.groupValues[1] to it.groupValues[2] }
            .toList()
    }

    private fun typeImports(types: List<String>): String =
        listOf("BigDecimal" to "java.math.BigDecimal", "Instant" to "java.time.Instant", "LocalDate" to "java.time.LocalDate")
            .filter { (name, _) -> types.any { it.removeSuffix("?") == name } }
            .joinToString("") { "import ${it.second}\n" }

    private fun screens(shape: LinesShape): Report {
        val next =
            mutableListOf(
                "./gradlew build    (the generated test runs on a real database)",
                "the lines have no permissions of their own: whoever reads or writes ${shape.parent} reads or writes them",
            )
        val page =
            "${WebCommand.WEB}/src/modules/${shape.module.kebab}/${EntityNames.words(shape.parent).joinToString("-")}"
        val written = workingDirectory.resolve("$page.tsx")
        val shown = Files.isRegularFile(written) && "RecordLines<" in Files.readString(written)
        var steps = plan.steps.toList()
        var error: String? = null
        if (args.flag("ui") && !Files.isRegularFile(written)) {
            val definition = EntityDefinitions.path(shape.module, shape.parent)
            if (args.dryRun) {
                steps = steps + ReportStep("run", "eolent-web screens (${tool.packageSpec})", "planned", "the screens of ${shape.parent}")
            } else {
                val (run, problem) =
                    tool.run("screens", listOf("--definition", definition, "--web", WebCommand.WEB), shape.module.app.root)
                steps = steps + run
                error = problem
            }
            next += listOf("eolent web sync", "cd ${WebCommand.WEB} && npm run typecheck && npm test")
        } else if (Files.isDirectory(workingDirectory.resolve(WebCommand.WEB))) {
            next += "eolent web sync    (the typed client gets the lines)"
            if (Files.isRegularFile(written) && !shown) {
                next +=
                    "the screens of ${shape.parent} do not show the lines: its page exists and is never overwritten. To have it " +
                    "written with the lines, delete $page.tsx, $page.messages.ts and $page.test.tsx (what you changed in them " +
                    "is lost: keep a copy) and run this command again with --ui"
            }
        }
        return Report(COMMAND, ok = error == null, dryRun = args.dryRun, steps = steps, error = error, next = next)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "entity add"
        const val MAX_INDEX_NAME = 63
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val TOTAL = Regex("""^([A-Za-z][A-Za-z0-9]*)=([A-Za-z][A-Za-z0-9]*)\*([A-Za-z][A-Za-z0-9]*)$""")
        val NUMBERS = setOf(FieldType.INT, FieldType.LONG, FieldType.DECIMAL)
        val TAKEN_TOTALS = setOf("id", "version", "createdat", "updatedat", "lines", "etag", "deletedat", "deletedby", "deletion", "number")
        val NOT_FOR_LINES =
            listOf(
                "delete" to "a line is removed by saving its record without it",
                "hard-delete" to "a line is removed by saving its record without it",
                "delete-permission" to "lines have no permissions of their own: the record's cover them",
                "no-create" to "lines are created through their record",
                "no-update" to "lines are changed through their record",
                "lookup" to "a lookup is a list a tenant manages, not the lines of a record",
                "row" to "a lookup is a list a tenant manages, not the lines of a record",
                "key" to "a key with a unique index would refuse two lines that swap it",
                "key-within" to "a key with a unique index would refuse two lines that swap it",
                "attachments" to "a line has no operations of its own, so it has no files",
                "history" to "a line's changes are in the history of its record",
                "bulk" to "lines are changed and removed through their record",
                "owned" to "a line is owned as its record is",
                "import" to "an import creates records, not their lines",
                "no-import" to "an import creates records, not their lines",
            )
    }
}
