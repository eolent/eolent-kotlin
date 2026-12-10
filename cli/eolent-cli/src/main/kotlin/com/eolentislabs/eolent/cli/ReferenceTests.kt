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
    fun body(fields: List<EntityField>): String =
        fields.filter { it.required }.joinToString(", ") {
            "\"${it.name}\" to " + if (it.reference != null) "new${it.reference}()" else testSample(it)
        }

    fun values(): Map<String, String> {
        val reference = own.fields.firstOrNull { it.reference != null }
        val required = own.fields.firstOrNull { it.reference != null && it.required }
        return mapOf(
            "TestCreateBody" to body(own.fields),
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

    private fun helper(target: ReferredEntity): String {
        val variable = target.plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
        return """
            |        // A ${EntityNames.words(
            target.entity,
        ).joinToString(" ")} of the development tenant, made by its use case, for a reference to point at.
            |        private fun new${target.entity}(): String {
            |            val body = mapOf<String, Any?>(${body(target.fields)})
            |            return TenantContext.inTenant(UUID.fromString(DevTokens.TENANT)) { $variable.create(body) }.id.toString()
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
        val fields =
            definition["fields"].toList().map { field ->
                EntityField(
                    name = field["name"].asString(),
                    type = FieldType.valueOf(field["type"].asString().uppercase(Locale.ROOT)),
                    required = field["required"].asBoolean(),
                    length = field["length"]?.asInt() ?: EntityField.DEFAULT_LENGTH,
                    reference = field["reference"]?.asString(),
                    values = field["values"]?.toList()?.map { it.asString() }.orEmpty(),
                    default = field["default"]?.asString(),
                )
            }
        return ReferredEntity(entity, definition["plural"].asString(), fields)
    }
}
