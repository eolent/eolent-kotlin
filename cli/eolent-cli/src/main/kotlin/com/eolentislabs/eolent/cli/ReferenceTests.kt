package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.util.Locale

/** An entity of the module as the generated test makes a row of it: its plural (the use case's name) and its fields. */
internal data class ReferredEntity(
    val entity: String,
    val plural: String,
    val fields: List<EntityField>,
    /** The natural key (`--key`): a new value in every row the test makes, so the unique index never refuses one. */
    val key: String? = null,
    /** The rule of `--owned` (`person` or `department`), or null: a row is made as a person of its own, never as the system. */
    val owned: String? = null,
)

/**
 * The parts of an entity's API test that make the rows its references point at: a helper `new<Entity>()` for every
 * entity it refers to (and, for a required reference of those, theirs first), each creating a row through the entity's
 * use case in the development tenant, and the body of a create, which names a new row for each required reference.
 */
internal class ReferenceTests(
    private val own: ReferredEntity,
    private val pkg: String,
    private val create: Boolean,
    private val referred: (String) -> ReferredEntity,
) {
    private val helpers = linkedMapOf<String, ReferredEntity>()

    init {
        own.fields.mapNotNull { it.reference }.forEach(::need)
    }

    private fun need(entity: String) {
        if (entity in helpers) return
        val target = if (entity == own.entity) own else referred(entity)
        helpers[entity] = target
        target.fields
            .filter { it.required }
            .mapNotNull { it.reference }
            .forEach(::need)
    }

    // The use cases the test injects, by variable: each helper's, and the entity's own when the API has no create.
    private val useCases: Map<String, String> =
        (helpers.values.map { it.plural } + listOfNotNull(own.plural.takeIf { !create }))
            .distinct()
            .associateBy { it.replaceFirstChar { c -> c.lowercase(Locale.ROOT) } }

    /** The fields a create sends: each required one, a required reference as a new row of its entity. */
    fun body(
        fields: List<EntityField>,
        key: String? = null,
    ): String =
        // A server field is written by the module only: never in a request.
        fields.filter { it.required && !it.server }.joinToString(", ") {
            "\"${it.name}\" to " +
                when {
                    it.reference != null -> "new${it.reference}()"
                    it.name == key -> uniqueSample(it)
                    else -> testSample(it)
                }
        }

    fun values(): Map<String, String> {
        val reference = own.fields.firstOrNull { it.reference != null }
        val required = own.fields.firstOrNull { it.reference != null && it.required }
        return mapOf(
            "TestCreateBody" to body(own.fields, own.key),
            "CreateCall" to createCall(own.plural.replaceFirstChar { it.lowercase(Locale.ROOT) }, own),
            "TestImports" to useCases.values.sorted().joinToString("\n") { "import $pkg.application.$it" },
            "TestInjections" to useCases.entries.joinToString("\n") { (variable, type) -> "        private val $variable: $type," },
            "TestHelpers" to helpers.values.joinToString("\n\n") { helper(it) },
            "FirstTarget" to (reference?.reference ?: ""),
            "requiredReference" to (required?.name ?: ""),
        )
    }

    fun flags(): Set<String> =
        setOfNotNull(
            "UseCases".takeIf { useCases.isNotEmpty() },
            "Helpers".takeIf { helpers.isNotEmpty() },
            "CreateRequiredReference".takeIf { create && own.fields.any { it.reference != null && it.required } },
        )

    // A row of an owned entity is made by a person who belongs to a department of their own, as a request makes it.
    fun createCall(
        variable: String,
        target: ReferredEntity,
    ): String =
        if (target.owned == null) {
            "$variable.create(body)"
        } else {
            "com.eolentislabs.eolent.kernel.access.RecordScopes.run(" +
                "com.eolentislabs.eolent.kernel.access.RecordScope(UUID.randomUUID(), setOf(UUID.randomUUID()))) { $variable.create(body) }"
        }

    private fun helper(target: ReferredEntity): String {
        val variable = target.plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
        return """
            |        // A ${EntityNames.words(
            target.entity,
        ).joinToString(" ")} of the development tenant, made by its use case, for a reference to point at.
            |        private fun new${target.entity}(): String {
            |            val body = mapOf<String, Any?>(${body(target.fields, target.key)})
            |            return TenantContext.inTenant(UUID.fromString(DevTokens.TENANT)) { ${createCall(variable, target)} }.id.toString()
            |        }
            """.trimMargin()
    }
}

/** Reads what the CLI needs from the other entities' definitions (`modules/<module>/entities/<Entity>.json`). */
internal object DefinitionReader {
    private val mapper = JsonMapper.builder().build()

    /** Whether the entity's definition marks it a lookup (`lookup: true`). */
    fun isLookup(
        module: ModuleNames,
        entity: String,
    ): Boolean {
        val file = module.app.root.resolve(EntityDefinitions.path(module, entity))
        return runCatching { mapper.readTree(Files.readString(file)) }.getOrNull()?.get("lookup")?.asBoolean() == true
    }

    /**
     * Another entity of the module as the generated test makes a row of it: from its definition, else (an entity made
     * before definitions existed) its plural from the manifest and the default field `name`.
     */
    fun referred(
        module: ModuleNames,
        manifest: JsonNode,
        entity: String,
    ): ReferredEntity {
        val file = module.app.root.resolve(EntityDefinitions.path(module, entity))
        val definition =
            runCatching { mapper.readTree(Files.readString(file)) }.getOrNull()
                ?: return ReferredEntity(
                    entity,
                    EntityDefinitions.pluralOf(manifest, entity),
                    listOf(EntityField("name", FieldType.STRING, required = true)),
                )
        val store = storeSource(module, entity)
        val fields =
            definition["fields"].toList().map { field ->
                val read =
                    EntityField(
                        name = field["name"].asString(),
                        type = FieldType.valueOf(field["type"].asString().uppercase(Locale.ROOT)),
                        required = field["required"].asBoolean(),
                        length = field["length"]?.asInt() ?: EntityField.DEFAULT_LENGTH,
                        // An add-on's record is a plain guid here: the module has no such entity.
                        reference =
                            field["reference"]
                                ?.asString()
                                ?.takeIf { definition["references"]?.get(field["name"].asString())?.get("module") == null },
                        values = field["values"]?.toList()?.map { it.asString() }.orEmpty(),
                        default = field["default"]?.asString(),
                        // Read-only is the number of --number: no request holds it, and it names the row.
                        server = field["readOnly"]?.asBoolean() == true,
                        numbered = field["readOnly"]?.asBoolean() == true,
                    )
                withPrecision(read, store)
            }
        // The key is not in the definition (@eolent/web has no such property): the store's findByKey names it last.
        val key = store?.let { Regex("""fun findByKey\([^)]*?(\w+): \w+\)""").find(it)?.groupValues?.get(1) }
        val owned =
            store?.let {
                Regex("""\) : (Person|Department)OwnedEntity\(\)""")
                    .find(it)
                    ?.groupValues
                    ?.get(1)
                    ?.lowercase(Locale.ROOT)
            }
        return ReferredEntity(entity, definition["plural"].asString(), fields, key, owned)
    }

    // The definition (definition.schema.json of @eolent/web) has no precision and scale, so a decimal's are read from its
    // column in the entity's store (`@field:Column(name = "rate", nullable = false, precision = 10, scale = 2)`); the
    // default stays where the store is missing or the column is not written that way.
    private fun withPrecision(
        field: EntityField,
        store: String?,
    ): EntityField {
        if (field.type != FieldType.DECIMAL || store == null) return field
        val pattern = Regex("""name = "${Regex.escape(field.column)}",[^)\n]*?precision = (\d+), scale = (\d+)""")
        val column = pattern.find(store) ?: return field
        return field.copy(precision = column.groupValues[1].toInt(), scale = column.groupValues[2].toInt())
    }

    private fun storeSource(
        module: ModuleNames,
        entity: String,
    ): String? {
        val folder = module.app.root.resolve("modules/${module.kebab}/${module.kebab}-infrastructure/src/main/kotlin")
        val file = folder.resolve(module.pkg.replace('.', '/')).resolve("infrastructure/Jpa${entity}Store.kt")
        return runCatching { Files.readString(file) }.getOrNull()
    }
}

/** A value of the key field [field] that is new in every row the generated test makes. */
internal fun uniqueSample(field: EntityField): String =
    when (field.type) {
        FieldType.INT -> "(1..Int.MAX_VALUE).random()"
        FieldType.LONG -> "(1..Long.MAX_VALUE).random()"
        FieldType.GUID -> "UUID.randomUUID().toString()"
        else -> "UUID.randomUUID().toString().take(${minOf(field.length, UUID_TEXT)})"
    }

private const val UUID_TEXT = 36
