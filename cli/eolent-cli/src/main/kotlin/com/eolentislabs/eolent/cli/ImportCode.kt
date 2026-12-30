package com.eolentislabs.eolent.cli

import java.util.Locale

/** The files the import of an entity adds: the operation with its wiring (API layer) and the reads it needs (infrastructure). */
@Suppress("TooManyFunctions")
internal class ImportCode(
    private val module: ModuleNames,
    private val shape: ImportShape,
    /** The name the entity's code has for it. */
    private val variable: String,
) {
    private val entity = shape.entity
    private val plural = shape.plural
    private val words = EntityNames.words(entity).joinToString(" ")
    private val department = shape.departmentWriteAll

    private fun named(link: ImportLink): String = "named" + link.text.replaceFirstChar { it.uppercase(Locale.ROOT) }

    private fun constants(): String = "${module.pascal}.$plural"

    /** `api/{Entity}Import.kt`: the row, the controller and the bean of the kernel's `ImportAction`. */
    fun api(): String = "package ${module.pkg}.api\n\n" + imports().joinToString("") { "import $it\n" } + declarations()

    private fun imports(): List<String> =
        listOfNotNull(
            "com.eolentislabs.eolent.kernel.access.DepartmentNames".takeIf { department != null },
            "com.eolentislabs.eolent.web.api.ImportAction",
            "com.eolentislabs.eolent.web.api.ImportEndpoints",
            "com.eolentislabs.eolent.web.api.ImportKey".takeIf { shape.key != null },
            "com.eolentislabs.eolent.web.api.ImportMatch".takeIf { shape.named.isNotEmpty() },
            "com.eolentislabs.eolent.web.api.ImportReference".takeIf { shape.named.isNotEmpty() },
            "com.eolentislabs.eolent.web.api.ImportReferences".takeIf { department != null },
            "com.eolentislabs.eolent.web.api.ImportResponse",
            "com.eolentislabs.eolent.web.security.EolentOperation",
            "${module.pkg}.application.Fields".takeIf { shape.key != null },
            "${module.pkg}.application.$plural",
            "${module.pkg}.infrastructure.${entity}ImportQueries".takeIf { shape.hasQueries },
            "jakarta.persistence.EntityManager".takeIf { shape.hasQueries },
            "jakarta.servlet.http.HttpServletRequest",
            "org.springframework.beans.factory.ObjectProvider".takeIf { department != null },
            "org.springframework.context.annotation.Bean",
            "org.springframework.context.annotation.Configuration",
            "org.springframework.web.bind.annotation.PostMapping",
            "org.springframework.web.bind.annotation.RestController",
        )

    private fun arguments(): String =
        buildString {
            line("module = \"${module.kebab}\",")
            line("entity = \"$entity\",")
            line("collectionPath = \"${shape.path}\",")
            line("operationPrefix = \"${shape.operationPrefix}\",")
            line("importPermission = \"${constants()}.Import\",")
            line("createPermission = \"${constants()}.Create\",")
            line("// What a create takes; any other property of a row is an error of the row.")
            line("properties = setOf(${shape.properties.joinToString { "\"$it\"" }}),")
            line("read = { ${entity}ImportRow(it) },")
            line("validate = { row -> rows.validateCreate(row.values) },")
            line("create = { row -> rows.create(row.values).id },")
            shape.key?.let { append(key(it)) }
            if (shape.named.isNotEmpty() || department != null) append(references())
            if (shape.secrets.isNotEmpty()) {
                line("// A secret never comes in by an import: a row that has one is refused.")
                line("secretProperties = setOf(${shape.secrets.joinToString { "\"$it\"" }}),")
            }
        }

    private fun declarations(): String {
        val given =
            listOfNotNull(
                "rows: $plural",
                "em: EntityManager".takeIf { shape.hasQueries },
                "departments: ObjectProvider<DepartmentNames>".takeIf { department != null },
            )
        // One parameter a line once they do not fit on one.
        val parameters =
            if (department == null) given.joinToString() else given.joinToString("") { "\n        $it," } + "\n    "
        val queries = if (shape.hasQueries) "        val queries = ${entity}ImportQueries(em)\n" else ""
        return """
            |
            |/** A row of the import of $words: the properties of the create request. A class of its own, for its action. */
            |class ${entity}ImportRow(
            |    val values: Map<String, Any?>,
            |)
            |
            |/**
            | * `POST ${shape.path}/actions/import` (hub spec/import.md): creates many rows in one unit of work, or checks them.
            | * The kernel does the work; the bean below says how one row is created.
            | */
            |@RestController
            |class ${entity}ImportController(
            |    private val imports: ImportEndpoints,
            |    private val action: ImportAction<${entity}ImportRow>,
            |) {
            |    @PostMapping("${shape.path}/actions/import")
            |    @EolentOperation(
            |        "${shape.operationPrefix}Import",
            |        idempotent = true,
            |        alsoRequires = ["${constants()}.Create"],
            |        dryRunUnkeyed = true,
            |    )
            |    fun importRows(request: HttpServletRequest): ImportResponse = imports.run(action, request)
            |}
            |
            |@Configuration(proxyBeanMethods = false)
            |class ${entity}ImportConfiguration {
            |    @Bean
            |    fun ${variable}ImportAction($parameters): ImportAction<${entity}ImportRow> {
            |
            """.trimMargin() +
            queries +
            "        return ImportAction(\n" +
            arguments() +
            "        )\n    }\n}\n"
    }

    // A line of the arguments of ImportAction.
    private fun StringBuilder.line(text: String) {
        append(" ".repeat(ARGUMENTS)).append(text).append('\n')
    }

    private fun key(key: ImportKeyShape): String =
        buildString {
            val name = key.field.name
            line("// A row whose $name a record already has is left out and counted as skipped.")
            line("key =")
            line("    ImportKey(")
            line("        property = \"$name\",")
            val parent = key.parent
            if (parent == null) {
                line("        of = { row -> ${compared(key.field)} },")
                line("        find = { row -> ${readKey(key.field)}?.let(queries::withKey) },")
            } else {
                line("        of = { row ->")
                line("            ${compared(parent)}?.let { parent -> ${compared(key.field)}?.let { parent to it } }")
                line("        },")
                line("        find = { row ->")
                line("            val parent = ${readKey(parent)}")
                line("            val key = ${readKey(key.field)}")
                line("            if (parent == null || key == null) null else queries.withKey(parent, key)")
                line("        },")
            }
            line("    ),")
        }

    // The value of a key as two rows of one request are compared; it never throws, the row may still be wrong.
    private fun compared(part: KeyPart): String {
        val value = "row.values[\"${part.name}\"]"
        return when (part.type) {
            "String" -> "($value as? String)?.takeIf { it.isNotBlank() }"
            "UUID" -> "$value?.toString()?.lowercase()"
            else -> "$value?.toString()"
        }
    }

    // The value as the create reads it; this runs only for a row that passed the validation.
    private fun readKey(part: KeyPart): String =
        when (part.type) {
            "String" -> "Fields.text(row.values, \"${part.name}\", Int.MAX_VALUE)"
            "UUID" -> "Fields.uuid(row.values, \"${part.name}\")"
            else -> "Fields.${part.type.lowercase(Locale.ROOT)}(row.values, \"${part.name}\")"
        }

    private fun references(): String =
        buildString {
            line("// A row may name a linked record by a text instead of its id.")
            line("references =")
            line("    listOf(")
            for (link in shape.named) {
                line("        ImportReference(")
                line("            \"${link.property}\",")
                line("            { names -> queries.${named(link)}(names).map { ImportMatch(it.first, it.second) } },")
                if (link.self) line("            selfReference = true,")
                line("        ),")
            }
            department?.let {
                line("        // Or the department of the row by its name, among those the caller may name.")
                line("        ImportReferences.department(")
                line("            \"$it\",")
                line("            departments.getIfAvailable { DepartmentNames.NONE },")
                line("        ),")
            }
            line("    ),")
        }

    /** `infrastructure/{Entity}ImportQueries.kt`. */
    fun queries(): String {
        val members = mutableListOf<String>()
        shape.key?.let { members += withKey(it) }
        shape.named.forEach { members += byName(it) }
        return """
            |package ${module.pkg}.infrastructure
            |
            |import jakarta.persistence.EntityManager
            |import java.util.UUID
            |
            |/**
            | * What the import of $words reads: through the application's entity manager, so the tenant, the record access and a
            | * soft delete decide what a row can name, as they do for every read of the caller.
            | */
            |class ${entity}ImportQueries(
            |    private val em: EntityManager,
            |) {
            |
            """.trimMargin() + members.joinToString("\n") + "}\n"
    }

    @Suppress("StringShouldBeRawString") // the generated lines are clearer with their indentation written out
    private fun withKey(key: ImportKeyShape): String {
        val parts = listOfNotNull(key.parent, key.field)
        val parameters = parts.joinToString { "${it.name}: ${it.type}" }
        val where = parts.joinToString(" and ") { "r.${it.name} = :${it.name}" }
        return "    /** The id of the $words with this key that the caller can see, or null. */\n" +
            "    fun withKey($parameters): UUID? =\n" +
            "        em\n" +
            "            .createQuery(\"select r.id from ${entity}Row r where $where\", UUID::class.java)\n" +
            parts.joinToString("") { "            .setParameter(\"${it.name}\", ${it.name})\n" } +
            "            .resultList\n" +
            "            .firstOrNull()\n"
    }

    private fun byName(link: ImportLink): String {
        val name = link.name!!
        val row = "${link.target}Row"
        val (by, body) =
            when (name.kind) {
                ImportNameKind.LOOKUP -> {
                    val where = "lower(trim(r.code)) in :names or lower(trim(r.name)) in :names"
                    "code or name" to
                        query("select r.code, r.name, r.id from $row r where $where", "names") +
                        "            .flatMap { listOf(it[0] as String to it[2] as UUID, it[1] as String to it[2] as UUID) }\n"
                }

                else -> {
                    ImportReader.words(name.property) to
                        if (name.type == "String") {
                            query("select r.${name.property}, r.id from $row r where lower(trim(r.${name.property})) in :names", "names") +
                                "            .map { it[0] as String to it[1] as UUID }\n"
                        } else {
                            byTypedKey(name, row)
                        }
                }
            }
        val head =
            "    // The records of ${link.target} that a text of `${link.text}` names by their $by.\n" +
                "    // The texts come trimmed, in lower case.\n" +
                "    fun ${named(link)}(names: List<String>): List<Pair<String, UUID>>"
        return if (body.startsWith("        val")) "$head {\n$body    }\n" else "$head =\n$body"
    }

    @Suppress("StringShouldBeRawString") // the generated lines are clearer with their indentation written out
    private fun query(
        jpql: String,
        parameter: String,
    ): String =
        "        em\n" +
            "            .createQuery(\n                \"$jpql\",\n                Array<Any>::class.java,\n            )\n" +
            "            .setParameter(\"$parameter\", $parameter)\n" +
            "            .resultList\n"

    // A number or id key: the texts that are one are read, and each found record answers every text that means its key.
    private fun byTypedKey(
        name: ImportName,
        row: String,
    ): String {
        val parse =
            when (name.type) {
                "Int" -> "text.toIntOrNull()"
                "Long" -> "text.toLongOrNull()"
                else -> "runCatching { UUID.fromString(text) }.getOrNull()"
            }
        return "        val texts = names.mapNotNull { text -> $parse?.let { it to text } }.groupBy({ it.first }, { it.second })\n" +
            "        if (texts.isEmpty()) return emptyList()\n" +
            "        val keys = texts.keys\n" +
            "        return " +
            query("select r.${name.property}, r.id from $row r where r.${name.property} in :keys", "keys")
                .trimStart() +
            "            .flatMap { found -> texts[found[0]].orEmpty().map { it to found[1] as UUID } }\n"
    }

    private companion object {
        const val ARGUMENTS = 12
    }
}

/** The method the use cases of an entity need for its import, put above `newRow` when an entity from before lacks it. */
internal const val VALIDATE_CREATE =
    "    /** Checks a create request as [create] does and writes nothing: the import asks it for a row that it then skips. */\n" +
        "    fun validateCreate(body: Map<String, Any?>) {\n" +
        "        newRow(body)\n" +
        "    }\n\n"
