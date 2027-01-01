package com.eolentislabs.eolent.cli

import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent action add <Module> <Entity> <verb> [--request name:type[:required|:<length>|:precision=P,S],...]
 * [--collection] [--response entity|<Record>]`: an action on one row of an entity (hub plan client-of-an-outside-service,
 * decision 2), `POST /api/v1/<plural>/{id}/actions/<verb>`, or with `--collection` on the whole collection (hub plan
 * collection-actions-and-failure-kinds, decisions 1 and 2), `POST /api/v1/<plural>/actions/<verb>`, with its request and
 * answer, the permission `<Module>.<Plural>.<Verb>`
 * after the entity's own, the manifest operation, the use case to fill in, its bean, and a test with and without the
 * permission. With `--collection --ui` the entity's list screen gets a button for it (`eolent-web collection-action`, decision 3).
 */
@Suppress("TooManyFunctions")
internal class ActionAdd(
    private val args: Args,
    private val workingDirectory: Path,
    tool: WebTool? = null,
) {
    private val button = ActionButton(args, tool)

    fun run(): Report {
        val (given, shapeProblem) = given()
        if (shapeProblem != null) return failed(shapeProblem)
        val (moduleName, entity, verb) = given!!
        val (request, requestProblem) = request()
        if (requestProblem != null) return failed(requestProblem)
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val module = ModuleNames(moduleName, app)
        val (found, foundProblem) = found(module, entity)
        if (foundProblem != null) return failed(foundProblem)
        val (manifest, plural, path) = found!!
        val collection = args.flag("collection")
        val record = args.option("response")?.takeIf { it != ENTITY }
        val variable = ApiRoute.of(manifest, entity, plural).variable
        val operationId = EntityNames.camel(module.kebab) + plural + verb
        val existing = manifest["operations"]?.firstOrNull { it["operationId"]?.asString() == operationId }?.get("path")?.asString()
        val action = Action(module, entity, plural, path, verb, request, record, collection, variable, existing)
        kindProblem(manifest, action)?.let { return failed(it) }
        button.problem(app, module, action.entity, action.collection, action.request)?.let { return failed(it) }
        val plan = FilePlan(workingDirectory, args.dryRun)
        val secrets = !collection && answerSecrets(plan, module, action)
        val lines = !collection && record == null && hasLines(manifest, "${module.pascal}.$entity")
        val seeded = Isolation.seeded(app)
        if (collection) {
            plan.template(
                "collection-action",
                TemplateEngine(
                    action.values(secrets),
                    action.flags(secrets) + Isolation.flags(seeded, EntityOperations()),
                ),
            )
        } else {
            val tests =
                ReferenceTests(DefinitionReader.referred(module, manifest, entity), module.pkg, create = false) {
                    DefinitionReader.referred(module, manifest, it)
                }
            val flags = action.flags(secrets, lines) + tests.flags() + Isolation.flags(seeded, EntityOperations())
            plan.template("action", TemplateEngine(action.values(secrets, lines) + tests.values(), flags))
        }
        addToManifest(manifest, action)
        val manifestPath = workingDirectory.relativize(module.manifest).toString()
        plan.change(manifestPath, Manifests.text(manifest), "the permission ${action.permission} and the operation ${action.operationId}")
        addPermissionConstant(plan, module, action)
        plan.commit(COMMAND)?.let { return it }
        val screens = if (args.flag("ui")) button.run(module, action.entity, action.verb, action.route, action.request) else null
        val next =
            listOfNotNull(
                Isolation.hint(app, seeded),
                if (collection) {
                    "write what the action does in ${action.className}.run: go through the ${action.plural}, call another service " +
                        "through its interface, save through the store and record the audit entry in the same unit of work"
                } else {
                    "write what the action does in ${action.className}.run: change the $entity, call another service through its " +
                        "interface, save through the store and record the audit entry in the same unit of work"
                },
                "grant ${action.permission} to the roles that may run it (POST ${action.route()})",
                "./gradlew build    (the generated test runs on a real database)",
            )
        return button.report(plan.steps, next, screens)
    }

    // The module, the entity and the verb in PascalCase, or what is wrong with the command line's words.
    private fun given(): Pair<Triple<String, String, String>?, String?> {
        val words = args.positional
        val (module, entity, verb) = Triple(words.getOrNull(MODULE_AT), words.getOrNull(ENTITY_AT), words.getOrNull(VERB_AT))
        val response = args.option("response") ?: ENTITY
        if (module == null || entity == null || verb == null) return null to "give the module, the entity and the verb: $SHAPE"
        if (args.flag("collection")) {
            when {
                args.option("response") == null -> {
                    return null to
                        "--collection needs --response <Record>: the action answers a record of its own, there is no one row to answer with"
                }

                response == ENTITY -> {
                    return null to
                        "--response entity is refused for a collection action: there is no one row to answer with; name a record (--response SyncResult)"
                }
            }
        }
        shapeProblem(words, listOf(module, entity), verb, response)?.let { return null to it }
        val pascal = verb.split('-').joinToString("") { it.replaceFirstChar { c -> c.uppercase(Locale.ROOT) } }
        return namesProblem(entity, pascal, response)?.let { null to it } ?: (Triple(module, entity, pascal) to null)
    }

    private fun shapeProblem(
        words: List<String>,
        names: List<String>,
        verb: String,
        response: String,
    ): String? =
        when {
            words.size > WORDS -> "unexpected '${words[WORDS]}'"
            names.any { !it.matches(PASCAL) } -> "give the module and the entity as one PascalCase word each"
            !verb.matches(VERB) -> "give the verb as one word or words joined by hyphens (confirm, refresh-availability)"
            response != ENTITY && !response.matches(PASCAL) -> "--response is entity (the default) or a record's PascalCase name"
            else -> null
        }

    // A verb that is an entity's own permission, or a record named as a class the action already writes.
    private fun namesProblem(
        entity: String,
        verb: String,
        response: String,
    ): String? =
        when {
            verb in RESERVED -> "$verb is an entity's own permission; give the action a verb of its own (Confirm)"

            response in
                setOf(
                    entity,
                    "$entity${verb}Action",
                    "$entity${verb}Request",
                )
            -> "--response $response is a name the action already uses"

            else -> null
        }

    // The module's manifest, the entity's plural and path (from its list operation), or why the action cannot be added.
    private fun found(
        module: ModuleNames,
        entity: String,
    ): Pair<Triple<ObjectNode, String, String>?, String?> {
        val manifest =
            Manifests.read(module.manifest)
                ?: return null to "there is no module ${module.pascal}: eolent module add ${module.pascal} first"
        if (!Manifests.hasEntity(manifest, entity)) {
            return null to "the module ${module.pascal} has no entity $entity: eolent entity add $entity --module ${module.pascal} first"
        }
        val list =
            manifest["operations"]?.firstOrNull {
                it["entity"]?.asString() == entity && it["operationId"]?.asString().orEmpty().endsWith("List")
            } ?: return null to "module.json has no list operation of $entity: not an entity made by eolent entity add"
        return Triple(manifest, list["permission"].asString().split('.')[1], list["path"].asString().removePrefix("/api/v1/")) to null
    }

    // An entity with lines answers with them, as its read does (hub spec/lines.md).
    private fun hasLines(
        manifest: ObjectNode,
        record: String,
    ): Boolean = manifest["entities"].values().any { it["linesOf"]?.asString() == record }

    // With secrets, the entity answers through the API's own record (whether each secret is set): the action does too, so the
    // controller's mapping becomes internal. True when the entity has secrets.
    private fun answerSecrets(
        plan: FilePlan,
        module: ModuleNames,
        action: Action,
    ): Boolean {
        val controller = controllerPath(module, action.plural)
        val text = workingDirectory.resolve(controller).takeIf(Files::isRegularFile)?.let(Files::readString) ?: return false
        val mapping = "fun ${action.entity}Record.response()"
        if (mapping !in text) return false
        if (action.record == null) {
            val changed = text.replace("private $mapping", "internal $mapping").toByteArray()
            plan.change(controller, changed, "the answer of ${action.entity} for its actions")
        }
        return true
    }

    // The request's fields: as for entity add, but only plain values (no secret, ref=, values=, default= or server).
    private fun request(): Pair<List<EntityField>, String?> {
        val text = args.option("request") ?: return emptyList<EntityField>() to null
        val fields = mutableListOf<EntityField>()
        for (item in text.split(',').map { it.trim() }) {
            val (field, problem) = EntityField.parse(item)
            if (problem != null) return emptyList<EntityField>() to "--request: $problem"
            if (!plain(field!!)) {
                return emptyList<EntityField>() to
                    "--request: the field ${field.name} takes required, a length or precision=P,S only (no secret, json, ref=, values=, group= or server)"
            }
            if (fields.any { it.name.equals(field.name, ignoreCase = true) }) {
                return emptyList<EntityField>() to
                    "--request: the field ${field.name} is given twice"
            }
            fields += field
        }
        return fields to null
    }

    private fun controllerPath(
        module: ModuleNames,
        plural: String,
    ): String = "modules/${module.kebab}/${module.kebab}-api/src/main/kotlin/${module.pkg.replace('.', '/')}/api/${plural}Controller.kt"

    // The permission right after the entity's last one (<Module>.<Plural> and below), and the operation.
    private fun addToManifest(
        manifest: ObjectNode,
        action: Action,
    ) {
        val permissions = manifest.withArray("permissions")
        if (permissions.none { it["name"]?.asString() == action.permission }) {
            val group = "${action.module.pascal}.${action.plural}"
            val last =
                (0 until permissions.size()).lastOrNull { i ->
                    permissions[i]["name"]?.asString().let {
                        it == group ||
                            it.orEmpty().startsWith("$group.")
                    }
                }
            val item =
                NODES
                    .objectNode()
                    .put("name", action.permission)
                    .put(
                        "displayName",
                        "${EntityNames.words(
                            action.verb,
                        ).joinToString(" ").replaceFirstChar { it.uppercase(Locale.ROOT) }} ${action.plural}",
                    ).put("parent", group)
            if (last == null) permissions.add(item) else permissions.insert(last + 1, item)
        }
        val operations = manifest.withArray("operations")
        if (operations.none { it["operationId"]?.asString() == action.operationId }) {
            operations.add(
                NODES
                    .objectNode()
                    .put("operationId", action.operationId)
                    .put("method", "POST")
                    .put("path", action.route())
                    .put("permission", action.permission)
                    .put("entity", action.entity),
            )
        }
    }

    // The permission's name among the entity's in the contracts (a file made by entity add); another file is left alone.
    private fun addPermissionConstant(
        plan: FilePlan,
        module: ModuleNames,
        action: Action,
    ) {
        val file = "modules/${module.kebab}/${module.kebab}-contracts/src/main/kotlin/${module.pkg.replace(
            '.',
            '/',
        )}/contracts/${action.plural}Permissions.kt"
        val text = workingDirectory.resolve(file).takeIf(Files::isRegularFile)?.let(Files::readString) ?: return
        val name = EntityNames.upperSnake(action.verb)
        val line = "    const val $name = \"${action.permission}\""
        if (line in text.lines() || !text.trimEnd().endsWith("}")) return
        plan.change(file, (text.trimEnd().removeSuffix("}") + line + "\n}\n").toByteArray(), "the name of ${action.permission}")
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    /** One action and the names derived from it. */
    private class Action(
        val module: ModuleNames,
        val entity: String,
        val plural: String,
        val path: String,
        val verb: String,
        val request: List<EntityField>,
        val record: String?,
        val collection: Boolean,
        /** The name the entity's code has for it. */
        val variable: String,
        /** The action the module has already, in the manifest; a repeat keeps its route. */
        existing: String?,
    ) {
        val className = "$entity${verb}Action"
        val route = existing?.substringAfterLast('/') ?: ApiNames.apiPath(verb)
        val permission = "${module.pascal}.$plural.$verb"
        val operationId = EntityNames.camel(module.kebab) + plural + verb
        val idParam = "${variable}Id"

        fun route(): String = if (collection) "/api/v1/$path/actions/$route" else "/api/v1/$path/{$idParam}/actions/$route"

        fun flags(
            secrets: Boolean,
            lines: Boolean = false,
        ): Set<String> =
            setOfNotNull(
                "Request".takeIf { request.isNotEmpty() },
                "Record".takeIf { record != null },
                "EntityAnswer".takeIf { record == null },
                "PlainAnswer".takeIf { record == null && !secrets && !lines },
                "Lines".takeIf { lines },
            )

        fun values(
            secrets: Boolean,
            lines: Boolean = false,
        ): Map<String, String> {
            val types = request.map { it.type }.toSet()
            return module.values() +
                mapOf(
                    "Entity" to entity,
                    "entity" to variable,
                    "entityWords" to EntityNames.words(entity).joinToString(" "),
                    "plural" to plural.replaceFirstChar { it.lowercase(Locale.ROOT) },
                    "pluralWords" to EntityNames.words(plural).joinToString(" "),
                    "path" to path,
                    "route" to route,
                    "Permission" to permission,
                    "operationId" to operationId,
                    "ActionClass" to className,
                    "actionBean" to className.replaceFirstChar { it.lowercase(Locale.ROOT) },
                    "RequestName" to "$entity${verb}Request",
                    "Record" to (record ?: ""),
                    "Answer" to (record ?: entity),
                    "AnswerType" to (record ?: if (lines) "${entity}Document" else entity),
                    "AnswerExpression" to if (record == null) variable else "$record($variable.id)",
                    // An entity with secrets answers through the API's own record (whether each secret is set).
                    "Respond" to if (secrets && record == null) ".response()" else "",
                    "RequestImports" to
                        listOfNotNull(
                            "import java.math.BigDecimal\n".takeIf { FieldType.DECIMAL in types },
                            "import java.time.Instant\n".takeIf { FieldType.DATETIME in types },
                            "import java.time.LocalDate\n".takeIf { FieldType.DATE in types },
                        ).joinToString(""),
                    "RequestProperties" to request.joinToString("\n") { "    val ${it.name}: ${it.kotlinType}," },
                    "RequestReads" to request.joinToString("\n") { "                ${it.name} = ${read(it)}," },
                    "TestRequestBody" to request.joinToString(", ") { "\"${it.name}\" to ${testSample(it)}" },
                )
        }

        private fun read(field: EntityField): String {
            val extra =
                when (field.type) {
                    FieldType.STRING -> ", ${field.length}"
                    FieldType.DECIMAL -> ", ${field.precision}, ${field.scale}"
                    else -> ""
                }
            val reader =
                when (field.type) {
                    FieldType.STRING -> "text"
                    FieldType.DATETIME -> "instant"
                    FieldType.GUID -> "uuid"
                    else -> field.type.name.lowercase(Locale.ROOT)
                }
            val call = "Fields.$reader(body, \"${field.name}\"$extra)"
            return if (field.required) "Fields.required($call, \"${field.name}\")" else call
        }
    }

    private companion object {
        const val COMMAND = "action add"
        const val ENTITY = "entity"
        const val SHAPE = "eolent action add <Module> <Entity> <verb>"

        /** `action`, `add`, the module, the entity, the verb. */
        const val WORDS = 5
        const val MODULE_AT = 2
        const val ENTITY_AT = 3
        const val VERB_AT = 4
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
        val VERB = Regex("^[A-Za-z][A-Za-z0-9]*(-[A-Za-z0-9]+)*$")
        val RESERVED = setOf("Read", "Create", "Update", "Delete")
        val NODES: JsonNodeFactory = JsonNodeFactory.instance

        // A verb is a row action or a collection action of an entity, never both (one permission, one verb); a collection action
        // is on a top-level entity (a path with no parent in it).
        fun kindProblem(
            manifest: ObjectNode,
            action: Action,
        ): String? {
            if (action.collection && action.path.contains('{')) {
                return "--collection is for a top-level entity: ${action.entity} is under ${action.path}"
            }
            val suffix = "/actions/${action.route}"
            val other =
                manifest["operations"]?.firstOrNull {
                    it["entity"]?.asString() == action.entity &&
                        it["method"]?.asString() == "POST" &&
                        it["path"]?.asString().orEmpty().endsWith(suffix) &&
                        it["path"].asString() != action.route()
                } ?: return null
            val kind = if (action.collection) "a row action" else "a collection action"
            return "${action.verb} is already $kind of ${action.entity} (${other["path"].asString()}): a verb is one or the other"
        }

        // A request field is a plain value: no secret (a credential is a setting), reference, fixed values, default or server.
        fun plain(field: EntityField): Boolean =
            field.type != FieldType.SECRET && field.type != FieldType.JSON && field.reference == null && field.values.isEmpty() &&
                field.default == null &&
                !field.server &&
                field.group == null
    }
}
