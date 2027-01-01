package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.ApiNames
import com.eolentislabs.eolent.cli.EntityField
import com.eolentislabs.eolent.cli.EntityNames
import com.eolentislabs.eolent.cli.ModuleNames

/** A file of the generated module, [path] from the application's root. */
internal data class GenFile(
    val path: String,
    val text: String,
)

/**
 * The code of a module over tables that another application made (hub ADR 0018): read-only entities over one table or
 * several that share a key. The build files and the module's guides are those of the module template.
 *
 * The generated files are text, each made where it is described, as eolent-dotnet has its generator.
 */
@Suppress("LargeClass", "TooManyFunctions", "LongMethod", "CyclomaticComplexMethod", "StringShouldBeRawString", "MaxLineLength")
internal class ImportGenerator(
    private val module: GenModule,
    private val names: ModuleNames,
    /** The names of the other modules the module refers to. */
    private val others: Map<String, ModuleNames>,
) {
    private val kebab = names.kebab

    fun files(): List<GenFile> =
        module.tables.map(::row) +
            listOfNotNull(time()) +
            module.entities.flatMap { entity ->
                listOfNotNull(
                    writer(entity)?.let { source("application", "${entity.name}Writer", it.port().first, it.port().second) },
                    writer(entity)?.writer()?.let { (imports, body) -> source("infrastructure", "Jpa${entity.name}Writer", imports, body) },
                    permissions(entity),
                    lookup(entity),
                    record(entity),
                    store(entity),
                    useCases(entity),
                    jpaStore(entity),
                    controller(entity),
                    configuration(entity),
                )
            }

    private fun writer(entity: GenEntity): ImportWriteGenerator? =
        if (entity.writable) ImportWriteGenerator(module, names, others, entity) else null

    // A source file of one layer: the package and imports follow from the layer, imports are sorted and only the used ones.
    private fun source(
        layer: String,
        name: String,
        imports: List<String>,
        body: String,
    ): GenFile {
        val pkg = "${names.pkg}.$layer"
        val used =
            imports
                .filter { it.substringBeforeLast('.') != pkg }
                // The one extension function is used after a dot, where a name does not count as a use.
                .filter { import -> uses(body, import.substringAfterLast('.')) || (import.endsWith(".page") && ".page(" in body) }
                .distinct()
                .sorted()
        val text =
            buildString {
                append("package ").append(pkg).append("\n\n")
                used.forEach { append("import ").append(it).append('\n') }
                if (used.isNotEmpty()) append('\n')
                append(body.trimEnd()).append('\n')
            }
        val path = "modules/$kebab/$kebab-$layer/src/main/kotlin/${names.pkg.replace('.', '/')}/$layer/$name.kt"
        return GenFile(path, text)
    }

    private fun uses(
        body: String,
        word: String,
    ): Boolean = Regex("(?<![A-Za-z0-9_.`])${Regex.escape(word)}(?![A-Za-z0-9_])").containsMatchIn(body)

    private fun row(table: GenTable): GenFile {
        val mysql = module.report.database == DbKind.MYSQL.provider
        val where = if (mysql) "catalog" else "schema"
        val body =
            buildString {
                append("/** A row of the table ${comment(table.source.table)}, which another application owns. */\n")
                append("@Entity(name = \"${table.rowClass}\")\n")
                append("@Table(name = ${quoted(table.source.table)}, $where = ${quoted(module.report.schema)})\n")
                append("@BoundTenant(\"$kebab\")\n")
                // Only what was given is sent, so the database keeps its own defaults and the other columns as they are.
                if (table.writable) append("@DynamicInsert\n@DynamicUpdate\n")
                append("@Filter(name = BoundFilters.TENANT, condition = \"'$kebab' in (:modules)\")\n")
                append("open class ${table.rowClass} : BoundTenantEntity() {\n")
                val members = mutableListOf<String>()
                if (!table.identifierIsKey && table.identifierMember != null) {
                    members +=
                        "    /** The identifier of the API, given by the database. */\n" +
                        "    @field:ImportedIdentifier\n" +
                        "    @field:Generated(event = [EventType.INSERT])\n" +
                        "    @field:Column(name = \"eolent_id\", insertable = false, updatable = false)\n" +
                        "    open var id: UUID? = null\n"
                }
                val about =
                    if (table.identifierIsKey) {
                        "The key of the table and the identifier of the API."
                    } else {
                        "The key of the table; it stays inside the application."
                    }
                val generated = if (table.keyGenerated) "    @field:GeneratedValue(strategy = GenerationType.IDENTITY)\n" else ""
                members +=
                    "    /** $about */\n" +
                    "    @field:Id\n" + generated +
                    "    @field:Column(name = ${quoted(table.keyColumn)})\n" +
                    "    open var key: ${table.keyType} = ${initial(table.keyType)}\n"
                table.columns.forEach { column ->
                    val declared =
                        if (column.optionalInRow) "${column.type}? = null" else "${column.type} = ${initial(column.type)}"
                    // Hibernate converts through the JDBC time zone (UTC in Eolent) and the JVM's otherwise, which moves a
                    // value without a zone: these types read what the column holds.
                    val direct =
                        when (column.type) {
                            "LocalDateTime" -> "    @field:JdbcType(LocalDateTimeJdbcType::class)\n"
                            "LocalDate" -> "    @field:JdbcType(LocalDateJdbcType::class)\n"
                            else -> ""
                        }
                    members +=
                        direct + "    @field:Column(name = ${quoted(column.source.column)}${access(table, column)})\n" +
                        "    open var ${backtick(column.member)}: $declared\n"
                }
                table.versionColumn?.let {
                    members +=
                        "    /** The version of the row, which the database keeps. */\n" +
                        "    @field:Generated(event = [EventType.INSERT, EventType.UPDATE])\n" +
                        "    @field:Column(name = ${quoted(it)}, insertable = false, updatable = false)\n" +
                        "    open var rowVersion: String? = null\n"
                }
                append(members.joinToString("\n"))
                append("}\n")
            }
        return source(
            "infrastructure",
            table.rowClass,
            listOf(
                "com.eolentislabs.eolent.data.BoundFilters",
                "com.eolentislabs.eolent.data.BoundTenant",
                "com.eolentislabs.eolent.data.BoundTenantEntity",
                "com.eolentislabs.eolent.data.ImportedIdentifier",
                "jakarta.persistence.Column",
                "jakarta.persistence.Entity",
                "jakarta.persistence.Id",
                "jakarta.persistence.Table",
                "org.hibernate.annotations.DynamicInsert",
                "org.hibernate.annotations.DynamicUpdate",
                "org.hibernate.annotations.Filter",
                "org.hibernate.annotations.Generated",
                "jakarta.persistence.GeneratedValue",
                "jakarta.persistence.GenerationType",
                "org.hibernate.annotations.JdbcType",
                "org.hibernate.type.descriptor.jdbc.LocalDateJdbcType",
                "org.hibernate.type.descriptor.jdbc.LocalDateTimeJdbcType",
                "org.hibernate.generator.EventType",
            ) + TYPE_IMPORTS,
            body,
        )
    }

    // Which statements of a written table carry a column.
    private fun access(
        table: GenTable,
        column: GenColumn,
    ): String =
        when {
            !table.writable -> ""
            column.written == "timeOfCreate" || column.written == "fixed" -> ", updatable = false"
            column.written == null && column.source.use !in setOf("field", "reference") -> ", insertable = false, updatable = false"
            else -> ""
        }

    private fun time(): GenFile? {
        if (!module.zoned) return null
        return source(
            "infrastructure",
            "${module.name}Time",
            listOf("java.time.Instant", "java.time.LocalDateTime", "java.time.ZoneId"),
            """
            |/** The zone of the times that the database keeps without one: the setting `$kebab.time-zone` (an IANA name), UTC by default. */
            |class ${module.name}Time(
            |    zone: String,
            |) {
            |    private val zoneId = ZoneId.of(zone.ifBlank { "UTC" })
            |
            |    /** The instant of a time of the database. */
            |    fun at(local: LocalDateTime): Instant = local.atZone(zoneId).toInstant()
            |
            |    /** The time of the database of an instant. */
            |    fun local(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, zoneId)
            |}
            """.trimMargin(),
        )
    }

    private fun permissions(entity: GenEntity): GenFile =
        source(
            "contracts",
            "${entity.plural}Permissions",
            emptyList(),
            """
            |/** The permissions of the ${entity.plural}, as the ${module.name} module's manifest declares them. */
            |object ${entity.plural}Permissions {
            |    const val READ = "${module.name}.${entity.plural}.Read"${if (entity.writable) writePermissions(entity) else ""}
            |}
            """.trimMargin(),
        )

    private fun writePermissions(entity: GenEntity): String =
        "\n    const val CREATE = \"${module.name}.${entity.plural}.Create\"" +
            "\n    const val UPDATE = \"${module.name}.${entity.plural}.Update\"" +
            if (entity.deletable) "\n    const val DELETE = \"${module.name}.${entity.plural}.Delete\"" else ""

    private fun lookup(entity: GenEntity): GenFile {
        val key = lookupKey(entity.root.keyType)
        return source(
            "contracts",
            "${entity.name}Lookup",
            listOf("java.util.UUID"),
            """
            |/** What another module learns about a record. */
            |data class ${entity.name}Info(
            |    val id: UUID,
            |    /** What names it to a person. */
            |    val name: String,
            |)
            |
            |/**
            | * The lookups other modules use instead of reading this module's tables (hub ADR 0009). A module that refers to these
            | * records declares this one under `dependencies`. The keys of the table are given only here, inside the application,
            | * never in the API. Call them inside a unit of work.
            | */
            |interface ${entity.name}Lookup {
            |    /** The records with these identifiers. */
            |    fun getMany(ids: Collection<UUID>): List<${entity.name}Info>
            |
            |    /** The identifiers of the records with these keys of the table. */
            |    fun idsOfKeys(keys: Collection<$key>): Map<$key, UUID>
            |
            |    /** The keys of the table of the records with these identifiers, for a module that writes a reference to them. */
            |    fun keysOfIds(ids: Collection<UUID>): Map<UUID, $key>
            |}
            """.trimMargin(),
        )
    }

    private fun record(entity: GenEntity): GenFile {
        val members = mutableListOf("    val id: UUID,")
        entity.properties.forEach { property ->
            val omit = if (property.omit && property.nullable) "    @get:JsonInclude(JsonInclude.Include.NON_NULL)\n" else ""
            // The annotation is read for the API's description only: the record is an answer, and nothing validates it.
            val digits =
                if (property.column.asText) {
                    "    // For the API's description only: nothing validates an answer.\n" +
                        "    @field:jakarta.validation.constraints.Pattern(regexp = $DIGITS)\n"
                } else {
                    ""
                }
            val type = if (property.column.asText) "String" else declared(property)
            members += "$omit$digits    val ${backtick(property.name)}: $type,"
        }
        entity.created?.let { members += "    /** When the other application says it was created. */\n    val createdAt: ${declared(it)}," }
        entity.updated?.let { members += "    /** When the other application says it was changed. */\n    val updatedAt: ${declared(it)}," }
        if (entity.versioned) {
            members +=
                "    /** The version of the record, from the versions of its rows; also the `ETag`. */\n    val version: String,"
        }
        val about =
            if (entity.source.rootOnly) {
                "Every row of the table, whatever its parts"
            } else {
                "A record of ${comment(
                    entity.root.source.table,
                )}"
            }
        val codes =
            entity.properties
                .filter { named(it) || (entity.writable && coded(it)) }
                .joinToString("") { codes(entity, it) }
        val readOnly = if (entity.writable) "" else " Read-only."
        return source(
            "application",
            entity.name,
            listOf("com.fasterxml.jackson.annotation.JsonInclude") + TYPE_IMPORTS,
            "/** $about, as the API shows it.$readOnly */\ndata class ${entity.name}(\n${members.joinToString("\n")}\n)$codes\n",
        )
    }

    // The names of the codes of a property as the API shows them, and for a written entity the code a request names.
    private fun codes(
        entity: GenEntity,
        property: GenProperty,
    ): String {
        val all = property.column.source.codes!!
        val members = mutableListOf<String>()
        if (named(property)) {
            val cases =
                all.filter { it.name != null }.joinToString("\n") {
                    "            ${literal(it.value)} -> ${literal(it.name!!)}"
                }
            members += "    fun name(code: String): String =\n        when (code) {\n$cases\n            else -> code\n        }\n"
        }
        if (entity.writable) {
            val cases = all.joinToString("\n") { "            ${literal(it.name ?: it.value)} -> ${literal(it.value)}" }
            members +=
                "    /** The stored code that a request names, or null for a name that is none. */\n" +
                "    fun code(name: String): String? =\n        when (name) {\n$cases\n            else -> null\n        }\n"
        }
        return "\n\n/** The codes of ${property.name}; a stored code without a name is shown as stored. */\n" +
            "object ${codesObject(entity, property)} {\n${members.joinToString("\n")}}"
    }

    private fun coded(property: GenProperty): Boolean = property.column.source.use != "reference" && property.column.source.codes != null

    private fun store(entity: GenEntity): GenFile {
        val lists = ImportListCode(entity)
        val body =
            """
            |/** Reads the records; the infrastructure layer implements it, inside the unit of work's transaction. */
            |interface ${entity.name}Store {
            |    /** One record, or null. */
            |    fun find(id: UUID): ${entity.name}?
            |
            |    /**
            |     * At most [limit] records that pass [filter], in its order, after the position [after]; null when there is no
            |     * such record to start after.
            |     */
            |    fun list(
            |        after: ${entity.name}Position?,
            |        filter: ${entity.name}Filter,
            |        limit: Int,
            |    ): ${entity.name}Page?
            |
            |    /** How many records the list has. */
            |    fun count(filter: ${entity.name}Filter): Long
            |}
            """.trimMargin()
        return source(
            "application",
            "${entity.name}Store",
            listOf("java.util.UUID", "java.math.BigDecimal", "java.time.LocalDate", "java.time.Instant") + lists.typeImports(),
            lists.types() + "\n" + body,
        )
    }

    private fun useCases(entity: GenEntity): GenFile {
        val writer = writer(entity)
        val dependencies =
            listOf("    private val store: ${entity.name}Store,", "    private val unitOfWork: UnitOfWork,") +
                if (writer == null) {
                    emptyList()
                } else {
                    listOf(
                        "    private val writer: ${entity.name}Writer,",
                        "    private val audit: AuditTrail,",
                        "    private val json: ObjectMapper,",
                    )
                }
        val about = if (writer == null) "reading only, the other application writes them" else "reading, creating and changing"
        val body =
            """
            |/** The use cases of the ${entity.plural}: $about. */
            |class ${entity.plural}(
            |${dependencies.joinToString("\n            |")}
            |) {
            |    fun get(id: String): ${entity.name} {
            |        val key = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException()
            |        return unitOfWork.run { store.find(key) } ?: throw NotFoundException()
            |    }
            |
            |    /** The records as [${entity.name}Store.list] gives them, with their number when [includeTotal]. */
            |    fun list(
            |        after: ${entity.name}Position?,
            |        filter: ${entity.name}Filter,
            |        limit: Int,
            |        includeTotal: Boolean,
            |    ): Pair<${entity.name}Page?, Long?> =
            |        unitOfWork.run {
            |            store.list(after, filter, limit) to (if (includeTotal) store.count(filter) else null)
            |        }
            """.trimMargin().replace("\n            |", "\n") + "\n" + (writer?.useCases() ?: "") + "}"
        return source(
            "application",
            entity.plural,
            listOf(
                "com.eolentislabs.eolent.kernel.audit.AuditChanges",
                "com.eolentislabs.eolent.kernel.audit.AuditKind",
                "com.eolentislabs.eolent.kernel.audit.AuditTrail",
                "com.eolentislabs.eolent.kernel.errors.ErrorCode",
                "com.eolentislabs.eolent.kernel.errors.ErrorType",
                "com.eolentislabs.eolent.kernel.errors.ModuleException",
                "com.eolentislabs.eolent.kernel.errors.NotFoundException",
                "com.eolentislabs.eolent.kernel.persistence.UniqueViolationException",
                "com.eolentislabs.eolent.kernel.persistence.UnitOfWork",
                "tools.jackson.databind.ObjectMapper",
                "tools.jackson.databind.node.ObjectNode",
                "java.util.UUID",
            ),
            body,
        )
    }

    private fun controller(entity: GenEntity): GenFile {
        val lists = ImportListCode(entity)
        val path = "/api/v1/${ApiNames.apiPath(entity.plural)}"
        val id = ApiNames.variable(entity.name) + "Id"
        val operation = EntityNames.camel(kebab) + entity.plural
        val etag = if (entity.versioned) "\n        Versions.setETag(response, found.version)" else ""
        val response = if (entity.versioned) "\n        response: HttpServletResponse," else ""
        val writes = writer(entity)?.handlers(path, id, operation).orEmpty()
        return source(
            "api",
            "${entity.plural}Controller",
            listOf(
                "com.eolentislabs.eolent.kernel.errors.PlatformErrors",
                "com.eolentislabs.eolent.kernel.errors.ProblemLocation",
                "com.eolentislabs.eolent.kernel.errors.ValidationException",
                "com.eolentislabs.eolent.web.api.EolentImported",
                "com.eolentislabs.eolent.web.api.EolentList",
                "com.eolentislabs.eolent.web.api.ListCursors",
                "com.eolentislabs.eolent.web.api.ListFilter",
                "com.eolentislabs.eolent.web.api.ListFilterType",
                "com.eolentislabs.eolent.web.api.ListPage",
                "com.eolentislabs.eolent.web.api.ListRequest",
                "com.eolentislabs.eolent.web.api.Versions",
                "com.eolentislabs.eolent.web.api.page",
                "com.eolentislabs.eolent.web.security.EolentOperation",
                "${names.pkg}.application.${entity.name}",
                "${names.pkg}.application.${entity.plural}",
                "${names.pkg}.application.${entity.name}Filter",
                "${names.pkg}.application.${entity.name}Position",
                "jakarta.servlet.http.HttpServletRequest",
                "jakarta.servlet.http.HttpServletResponse",
                "org.springframework.web.bind.annotation.GetMapping",
                "org.springframework.web.bind.annotation.PatchMapping",
                "org.springframework.web.bind.annotation.PathVariable",
                "org.springframework.web.bind.annotation.PostMapping",
                "org.springframework.web.bind.annotation.RequestBody",
                "org.springframework.web.bind.annotation.RestController",
            ) + TYPE_IMPORTS + if (entity.deletable) listOf("org.springframework.web.bind.annotation.DeleteMapping") else emptyList(),
            """
            |/** The ${entity.plural} over HTTP: a list and one record, each declared in the manifest. $NOTICE */
            |@RestController
            |class ${entity.plural}Controller(
            |    private val records: ${entity.plural},
            |    private val cursors: ListCursors,
            |) {
            |    @GetMapping("$path")
            |    @EolentOperation("${operation}List")
            |    @EolentImported
            |    // The order of the key of the table is stable and indexed; the key itself is never shown.
            |    @EolentList(sortable = [${lists.sortable()}], defaultSort = "id", filters = [${lists.declaredFilters()}], searchable = true)
            |    fun list(request: ListRequest): ListPage<${entity.name}> {
            |${lists.handler().replace("\n", "\n            |")}
            |    }
            |
            |    @GetMapping("$path/{$id}")
            |    @EolentOperation("${operation}Get")
            |    @EolentImported
            |    fun get(
            |        @PathVariable $id: String,$response
            |    ): ${entity.name} {
            |        val found = records.get($id)$etag
            |        return found
            |    }
            |
            |    private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))
            |}
            """.trimMargin().replace("    private fun invalid", "${writes.trimStart('\n')}\n    private fun invalid"),
        )
    }

    private fun configuration(entity: GenEntity): GenFile {
        val external = lookups(entity)
        val variable = entity.name.replaceFirstChar { it.lowercase() }
        val parameters = mutableListOf("        em: EntityManager,")
        val arguments = mutableListOf("em")
        if (entity.zoned) {
            parameters += "        @Value(\"\\\${$kebab.time-zone:UTC}\") zone: String,"
            arguments += "${module.name}Time(zone)"
        }
        external.forEach { (moduleName, name) ->
            parameters += "        ${parameter(moduleName, name)}: ${name}Lookup,"
            arguments += parameter(moduleName, name)
        }
        val writer = writer(entity)
        var writerBean = ""
        var useCases =
            "    fun ${entity.plural.replaceFirstChar { it.lowercase() }}(\n" +
                "        store: ${entity.name}Store,\n" +
                "        unitOfWork: UnitOfWork,\n" +
                "    ): ${entity.plural} = ${entity.plural}(store, unitOfWork)"
        if (writer != null) {
            val beans = writer.beanParameters()
            writerBean =
                "\n    @Bean\n    fun ${variable}Writer(\n" +
                beans.first.joinToString("") { "        $it,\n" } +
                "    ): ${entity.name}Writer = Jpa${entity.name}Writer(${beans.second.joinToString()})\n"
            useCases =
                "    fun ${entity.plural.replaceFirstChar { it.lowercase() }}(\n" +
                "        store: ${entity.name}Store,\n" +
                "        unitOfWork: UnitOfWork,\n" +
                "        writer: ${entity.name}Writer,\n" +
                "        audit: AuditTrail,\n" +
                "        json: ObjectMapper,\n" +
                "    ): ${entity.plural} = ${entity.plural}(store, unitOfWork, writer, audit, json)"
        }
        return source(
            "api",
            "${entity.name}Configuration",
            external.map { (moduleName, name) -> "${others.getValue(moduleName).pkg}.contracts.${name}Lookup" } +
                listOf(
                    "com.eolentislabs.eolent.kernel.audit.AuditTrail",
                    "com.eolentislabs.eolent.kernel.ids.IdGenerator",
                    "tools.jackson.databind.ObjectMapper",
                    "java.time.Clock",
                    "${names.pkg}.application.${entity.name}Writer",
                    "${names.pkg}.infrastructure.Jpa${entity.name}Writer",
                    "com.eolentislabs.eolent.kernel.persistence.UnitOfWork",
                    "${names.pkg}.application.${entity.name}Store",
                    "${names.pkg}.application.${entity.plural}",
                    "${names.pkg}.infrastructure.Jpa${entity.name}Store",
                    "${names.pkg}.infrastructure.${module.name}Time",
                    "jakarta.persistence.EntityManager",
                    "org.springframework.beans.factory.annotation.Value",
                    "org.springframework.context.annotation.Bean",
                    "org.springframework.context.annotation.Configuration",
                ),
            """
            |/** The beans of the ${entity.plural}: the store, which is also the lookup for other modules, and the use cases. */
            |@Configuration(proxyBeanMethods = false)
            |class ${entity.name}Configuration {
            |    @Bean
            |    fun ${variable}Store(
            |${parameters.joinToString("\n")}
            |    ): Jpa${entity.name}Store = Jpa${entity.name}Store(${arguments.joinToString()})
            |
            |WRITER_BEAN
            |    @Bean
            |USE_CASES
            |}
            """.trimMargin().replace("WRITER_BEAN\n", writerBean + if (writer == null) "" else "\n").replace("USE_CASES", useCases),
        )
    }

    private fun lookups(entity: GenEntity): List<Pair<String, String>> =
        entity.references
            .filter { it.module != null }
            .map { it.module!! to it.entity }
            .distinct()

    private fun parameter(
        moduleName: String,
        entity: String,
    ): String = moduleName.replaceFirstChar { it.lowercase() } + entity

    // Without a text field, a record is named by the end of its id (as one of `entity add` is) and searched by it: a picker
    // asks with q. No index holds it: the rows are scanned.
    private fun shortIdSearch(identifier: String): String {
        val text = shortId(identifier)
        return """
            |        filter.searchText?.takeIf { it.isNotBlank() }?.let { asked ->
            |            val part = asked.trim().lowercase()
            |            if (part.length < $SHORT_ID_PART) {
            |                conditions += "1 = 0"
            |            } else {
            |                conditions += "$text like :search escape '!'"
            |                val literal = part.replace("!", "!!").replace("%", "!%").replace("_", "!_")
            |                parameters["search"] = "%${'$'}literal%"
            |            }
            |        }
            |
            """.trimMargin()
    }

    // What q of the list searches: the text that names a record, its shown number or the end of its id, and the codes.
    private fun search(
        entity: GenEntity,
        identifier: String,
    ): String {
        val named = entity.display?.takeIf { !it.column.number }
        val texts = (listOfNotNull(named) + entity.searched).map { "lower(${it.part.alias}.${it.column.member}) like :search escape '!'" }
        entity.number?.let { return numberSearch(it, texts) }
        if (named == null) return if (texts.isEmpty()) shortIdSearch(identifier) else shortIdOrTextSearch(identifier, texts)
        return """
            |        filter.searchText?.takeIf { it.isNotBlank() }?.let { text ->
            |            // The escape character keeps % and _ of the text literal.
            |            conditions += "${either(texts)}"
            |            val literal = text.lowercase().replace("!", "!!").replace("%", "!%").replace("_", "!_")
            |            parameters["search"] = "%${'$'}literal%"
            |        }
            |
            """.trimMargin()
    }

    // The end of an id as text: MySQL keeps a UUID as 16 bytes, PostgreSQL has a type of its own.
    private fun shortId(identifier: String): String =
        if (module.report.database == DbKind.MYSQL.provider) {
            "lower(right(cast(function('hex', $identifier) as string), 8))"
        } else {
            "right(cast($identifier as string), 8)"
        }

    private fun either(conditions: List<String>): String = conditions.singleOrNull() ?: conditions.joinToString(" or ", "(", ")")

    // No text names the record: q is its short id, or a text of a code.
    private fun shortIdOrTextSearch(
        identifier: String,
        texts: List<String>,
    ): String =
        """
        |        filter.searchText?.takeIf { it.isNotBlank() }?.let { asked ->
        |            val part = asked.trim().lowercase()
        |            val byId = "${shortId(identifier)} like :search escape '!'"
        |            val byText = "${texts.joinToString(" or ")}"
        |            conditions += if (part.length < $SHORT_ID_PART) "(${'$'}byText)" else "(${'$'}byId or ${'$'}byText)"
        |            val literal = part.replace("!", "!!").replace("%", "!%").replace("_", "!_")
        |            parameters["search"] = "%${'$'}literal%"
        |        }
        |
        """.trimMargin()

    // People use the key as a number: q is that number, as it is written, and never a part of one.
    private fun numberSearch(
        number: GenProperty,
        texts: List<String>,
    ): String {
        val key = "${number.part.alias}.${number.column.member}"
        // Only the way the number is written out finds it: not 007, +7 or -0.
        val type = number.column.type
        val parse = "text.trim().let { asked -> asked.to${type}OrNull()?.takeIf { it.toString() == asked } }"
        val start =
            """
            |        filter.searchText?.takeIf { it.isNotBlank() }?.let { text ->
            |            // People use the key as a number: q is that number, as it is written.
            |            val number = $parse
            |
            """.trimMargin()
        val rest =
            if (texts.isEmpty()) {
                """
                |            if (number == null) {
                |                conditions += "1 = 0"
                |            } else {
                |                conditions += "$key = :number"
                |                parameters["number"] = number
                |            }
                |        }
                |
                """.trimMargin()
            } else {
                """
                |            // The escape character keeps % and _ of the text literal.
                |            val byText = "${either(texts)}"
                |            val literal = text.lowercase().replace("!", "!!").replace("%", "!%").replace("_", "!_")
                |            parameters["search"] = "%${'$'}literal%"
                |            if (number == null) {
                |                conditions += byText
                |            } else {
                |                conditions += "(${'$'}byText or $key = :number)"
                |                parameters["number"] = number
                |            }
                |        }
                |
                """.trimMargin()
            }
        return start + rest
    }

    private fun jpaStore(entity: GenEntity): GenFile {
        val query = EntityQuery(entity)
        val stored = ImportListStore(entity)
        val external = lookups(entity)
        val constructor = mutableListOf("    private val em: EntityManager,")
        if (entity.zoned) constructor += "    private val time: ${module.name}Time,"
        external.forEach { (moduleName, name) -> constructor += "    private val ${parameter(moduleName, name)}: ${name}Lookup," }
        val root = entity.root
        val identifier = root.identifierMember!!
        val key = lookupKey(root.keyType)
        val toKey = if (root.keyType == "Int") "keys.map { it.toInt() }" else "keys"
        val fromKey = if (root.keyType == "Int") "(it[0] as Int).toLong()" else "it[0] as $key"
        val display =
            entity.display?.let {
                val value = "it.${backtick(it.name)}"
                when {
                    it.column.number && !it.column.asText -> "$value.toString()"
                    it.nullable -> "$value ?: it.id.toString()"
                    else -> value
                }
            } ?: "it.id.toString()"
        val search = search(entity, "r.$identifier")
        val body =
            """
            |/**
            | * Reads the records from the tables. The data layer lets only the bound tenant see them, and a record is there when
            | * its required parts are (hub ADR 0018, decision 13).
            | */
            |class Jpa${entity.name}Store(
            |${constructor.joinToString("\n")}
            |) : ${entity.name}Store,
            |    ${entity.name}Lookup {
            |    override fun find(id: UUID): ${entity.name}? = show(rows(listOf("r.$identifier = :id"), mapOf("id" to id))).singleOrNull()
            |
            |${stored.list(query.items.map { it.first }).replace("\n", "\n            |")}
            |
            |    override fun count(filter: ${entity.name}Filter): Long {
            |        val (conditions, parameters) = conditions(filter)
            |        // With the joins of the list: it counts the records that are there, and a search may name a part.
            |        val query = em.createQuery("select count(r) from ${escaped(
                query.from,
            )}${escaped(query.joins)}${'$'}{where(conditions)}", Long::class.javaObjectType)
            |        parameters.forEach { (name, value) -> query.setParameter(name, value) }
            |        return query.singleResult
            |    }
            |
            |    override fun getMany(ids: Collection<UUID>): List<${entity.name}Info> =
            |        if (ids.isEmpty()) {
            |            emptyList()
            |        } else {
            |            show(rows(listOf("r.$identifier in :ids"), mapOf("ids" to ids))).map { ${entity.name}Info(it.id, $display) }
            |        }
            |
            |    // By the root table alone, as a reference within the module: a record that lacks a part is still the one referred to.
            |    override fun idsOfKeys(keys: Collection<$key>): Map<$key, UUID> =
            |        if (keys.isEmpty()) {
            |            emptyMap()
            |        } else {
            |            em
            |                .createQuery("select r.key, r.$identifier from ${root.rowClass} r where r.key in :keys", Array<Any?>::class.java)
            |                .setParameter("keys", $toKey)
            |                .resultList
            |                .associate { ($fromKey) to (it[1] as UUID) }
            |        }
            |
            |    override fun keysOfIds(ids: Collection<UUID>): Map<UUID, $key> =
            |        if (ids.isEmpty()) {
            |            emptyMap()
            |        } else {
            |            em
            |                .createQuery("select r.key, r.$identifier from ${root.rowClass} r where r.$identifier in :ids", Array<Any?>::class.java)
            |                .setParameter("ids", ids)
            |                .resultList
            |                .associate { (it[1] as UUID) to ($fromKey) }
            |        }
            |
            |    private fun conditions(filter: ${entity.name}Filter): Pair<MutableList<String>, MutableMap<String, Any>> {
            |        val conditions = mutableListOf<String>()
            |        val parameters = mutableMapOf<String, Any>()
            |        filter.ids?.let {
            |            conditions += "r.$identifier in :ids"
            |            parameters["ids"] = it
            |        }
            |${stored.conditions().trimEnd().replace("\n", "\n            |")}
            |$search        return conditions to parameters
            |    }
            |${stored.helpers().replace("\n", "\n            |")}
            |
            |    private fun where(conditions: List<String>): String = if (conditions.isEmpty()) "" else " where " + conditions.joinToString(" and ")
            |
            |    private fun rows(
            |        conditions: List<String>,
            |        parameters: Map<String, Any>,
            |        limit: Int? = null,
            |        order: String = "r.key",
            |    ): List<Array<Any?>> {
            |        val query =
            |            em.createQuery(
            |                "select ${query.select} from ${escaped(
                query.from,
            )}${escaped(query.joins)}${'$'}{where(conditions)} order by ${'$'}order",
            |                Array<Any?>::class.java,
            |            )
            |        parameters.forEach { (name, value) -> query.setParameter(name, value) }
            |        limit?.let(query::setMaxResults)
            |        return query.resultList
            |    }
            |
            |${show(entity, query)}
            |}
            """.trimMargin()
        return source(
            "infrastructure",
            "Jpa${entity.name}Store",
            external.flatMap { (moduleName, name) -> listOf("${others.getValue(moduleName).pkg}.contracts.${name}Lookup") } +
                listOf(
                    "com.eolentislabs.eolent.kernel.persistence.RowVersions",
                    "${names.pkg}.application.${entity.name}",
                    "${names.pkg}.application.${entity.name}Store",
                    "${names.pkg}.application.${entity.name}Filter",
                    "${names.pkg}.application.${entity.name}Page",
                    "${names.pkg}.application.${entity.name}Position",
                    "com.eolentislabs.eolent.kernel.persistence.ValueFilter",
                    "${names.pkg}.contracts.${entity.name}Info",
                    "${names.pkg}.contracts.${entity.name}Lookup",
                    "jakarta.persistence.EntityManager",
                ) +
                entity.properties.filter { named(it) }.map { "${names.pkg}.application.${codesObject(entity, it)}" } +
                TYPE_IMPORTS,
            body,
        )
    }

    // The query of an entity: the rows of its parts, the identifiers of what they refer to within the module, and the key.
    private inner class EntityQuery(
        entity: GenEntity,
    ) {
        private val internal = entity.references.filter { it.target != null }

        /** The names of the selected items, in their order. */
        val items: List<Pair<String, String>> =
            entity.parts.map { it.alias to it.table.rowClass + if (it.optional) "?" else "" } +
                internal.map { it.alias to "UUID?" }

        val select: String =
            (entity.parts.map { it.alias } + internal.map { "${it.alias}.${it.target!!.identifierMember}" } + "r.key").joinToString()

        val from: String = "${entity.root.rowClass} r"

        val joins: String =
            entity.parts.drop(1).joinToString("") { part ->
                val join = if (part.optional) " left join " else " join "
                "$join${part.table.rowClass} ${part.alias} on ${part.alias}.key = r.key"
            } +
                internal.joinToString("") {
                    " left join ${it.target!!.rowClass} ${it.alias} on ${it.alias}.key = ${it.property.part.alias}.${it.property.column.member}"
                }
    }

    private fun show(
        entity: GenEntity,
        query: EntityQuery,
    ): String {
        val lines = mutableListOf<String>()
        lines += "    private fun show(rows: List<Array<Any?>>): List<${entity.name}> {"
        val external = entity.references.filter { it.module != null }
        external.forEach { reference ->
            val property = reference.property
            val part = entity.parts.indexOf(property.part)
            val row = property.part.table.rowClass + if (property.part.optional) "?" else ""
            val dot = if (property.part.optional) "?." else "."
            val member = backtick(property.column.member)
            val access = "(it[$part] as $row)$dot$member"
            val kind = lookupKey(property.column.type)
            val convert = if (property.column.type == "Int") "toLong()" else null
            val value =
                when {
                    property.column.nullable || property.part.optional -> convert?.let { "$access?.$it" } ?: access
                    else -> convert?.let { "$access.$it" } ?: access
                }
            val collect = if (property.column.nullable || property.part.optional) "rows.mapNotNull { $value }" else "rows.map { $value }"
            lines += "        // The keys of the ${reference.entity} records, as $kind; the other module says which identifiers they have."
            lines += "        val ${reference.alias} = ${parameter(reference.module!!, reference.entity)}.idsOfKeys($collect.distinct())"
        }
        lines += "        return rows.map { row ->"
        query.items.forEachIndexed { index, (alias, type) -> lines += "            val $alias = row[$index] as $type" }
        lines += "            ${entity.name}("
        lines += "                id = checkNotNull(r.${entity.root.identifierMember}),"
        entity.properties.forEach { lines += "                ${backtick(it.name)} = ${value(entity, it)}," }
        entity.created?.let { lines += "                createdAt = ${value(entity, it)}," }
        entity.updated?.let { lines += "                updatedAt = ${value(entity, it)}," }
        if (entity.versioned) {
            val versions = entity.parts.joinToString { it.alias + (if (it.optional) "?." else ".") + "rowVersion" }
            lines += "                version = RowVersions.combine($versions),"
        }
        lines += "            )"
        lines += "        }"
        lines += "    }"
        return lines.joinToString("\n")
    }

    // The value of a property from the rows of the query: converted where the row holds another type, named where a code.
    private fun value(
        entity: GenEntity,
        property: GenProperty,
    ): String {
        val column = property.column
        val missing = property.part.optional
        val access = property.part.alias + (if (missing) "?." else ".") + backtick(column.member)
        val accessNullable = column.nullable || missing
        // The database gives a value where none was sent, so the column of a row that was read has one.
        if (column.defaulted && !column.nullable && column.source.use != "reference") {
            val checked = column.copy(defaulted = false)
            return value(entity, property.copy(column = checked)).let { read ->
                if (missing) read else read.replaceFirst(access, "checkNotNull($access)")
            }
        }
        if (column.source.use == "reference") {
            val reference = entity.references.first { it.property == property }
            if (reference.target != null) return if (property.nullable) reference.alias else "checkNotNull(${reference.alias})"
            val key = if (column.type == "Int") "it.toLong()" else "it"
            return when {
                accessNullable -> {
                    "$access?.let { ${reference.alias}[$key] }"
                }

                else -> {
                    val direct = if (column.type == "Int") "$access.toLong()" else access
                    if (property.nullable) "${reference.alias}[$direct]" else "${reference.alias}.getValue($direct)"
                }
            }
        }
        val codes = column.source.codes
        if (codes != null) {
            val text =
                when {
                    column.type == "String" -> access
                    accessNullable -> "$access?.toString()"
                    else -> "$access.toString()"
                }
            if (!named(property)) return text
            val name = codesObject(entity, property)
            return if (accessNullable) "$text?.let { $name.name(it) }" else "$name.name($text)"
        }
        if (column.asText) return "$access.toString()"
        if (column.type != "LocalDateTime") return access
        return if (accessNullable) "$access?.let { time.at(it) }" else "time.at($access)"
    }

    private fun named(property: GenProperty): Boolean =
        property.column.source.use != "reference" && property.column.source.codes
            ?.any { it.name != null } == true

    private fun codesObject(
        entity: GenEntity,
        property: GenProperty,
    ): String = entity.name + ImportModel.pascal(property.name) + "Codes"

    private fun declared(property: GenProperty): String = property.type + if (property.nullable) "?" else ""

    companion object {
        // The number of a 64-bit key in the description: the digits, with a sign when it is negative.
        private const val DIGITS = "\"^(0|-?[1-9][0-9]*)\$\""

        // The shortest part of a short id that a search takes.
        const val SHORT_ID_PART = 4

        const val NOTICE = "Changes that the other application makes are not shown in the history of the record."

        private val TYPE_IMPORTS =
            listOf("java.math.BigDecimal", "java.time.Instant", "java.time.LocalDate", "java.time.LocalDateTime", "java.util.UUID")

        /** The class of a key in a lookup: every whole number is a `Long`, so a column of another module converts to it. */
        fun lookupKey(type: String): String = if (type == "Int") "Long" else type

        /** A text as a Kotlin string literal. */
        fun literal(text: String): String = "\"" + escaped(text) + "\""

        fun escaped(text: String): String =
            text
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\$", "\\\$")
                .replace("\n", "\\n")
                .replace("\r", "\\r")

        /** A table or column name for `@Table` and `@Column`, quoted, so that no naming strategy and no keyword changes it. */
        fun quoted(name: String): String {
            if ('`' in name) throw ImportException("the name $name holds a backtick, which the generator cannot quote")
            return literal("`$name`")
        }

        /** A name of the database in a comment, which it may not close. */
        fun comment(text: String): String = text.replace("*/", "* /").replace("\n", " ")

        fun backtick(name: String): String = if (name in EntityField.KOTLIN_KEYWORDS) "`$name`" else name

        fun initial(type: String): String =
            when (type) {
                "String" -> "\"\""
                "Int" -> "0"
                "Long" -> "0L"
                "BigDecimal" -> "BigDecimal.ZERO"
                "Boolean" -> "false"
                "LocalDate" -> "LocalDate.EPOCH"
                "LocalDateTime" -> "LocalDateTime.MIN"
                "Instant" -> "Instant.EPOCH"
                else -> "UUID(0, 0)"
            }
    }
}
