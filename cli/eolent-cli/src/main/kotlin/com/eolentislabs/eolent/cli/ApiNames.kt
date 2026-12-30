package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import java.util.Locale

/** How the name of a new entity appears in the API and in the code. What a command uses for an entity is its [ApiRoute]. */
internal object ApiNames {
    // Where a word of a PascalCase name begins: after a small letter or a digit, and before the last capital of an
    // abbreviation (VATRate is VAT and Rate), whose plural stays with it (APIs is one word). eolent-dotnet has the same
    // expression, so both give the same path.
    private val wordStart = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])(?![A-Z]s(?![a-z]))")

    /** The path segment of a new entity with this plural: lower case, a hyphen between the words (api-conventions 2). */
    fun apiPath(plural: String): String = plural.split(wordStart).joinToString("-").lowercase(Locale.ROOT)

    /** The camelCase name of a new entity: its variable in the code, and with `Id` the id in the path of a record. */
    fun variable(entity: String): String {
        val head = entity.split(wordStart).first()
        return head.lowercase(Locale.ROOT) + entity.substring(head.length)
    }
}

/**
 * Where an entity's list and records are in the API, and the entity's name in the code. An entity that exists keeps what
 * its own operations in module.json say (an earlier release wrote `v-a-t-classes` and `vATClassId`); every other one
 * takes the rule of [ApiNames]. Every command asks here, so the manifest, the code and the definition agree.
 *
 * @property path the segment of the list under `/api/v1`.
 * @property variable the camelCase name of the entity: in the code, and with `Id` in the path of a record.
 */
internal data class ApiRoute(
    val path: String,
    val variable: String,
) {
    /** The id in the path of a record. */
    val idParam: String get() = variable + "Id"

    /** The path of the list. */
    val collection: String get() = "/api/v1/$path"

    /** The path of a record. */
    val item: String get() = "$collection/{$idParam}"

    companion object {
        private val LIST = Regex("""^/api/v1/([a-z0-9-]+)$""")
        private val RECORD = Regex("""^/api/v1/([a-z0-9-]+)/\{([A-Za-z0-9]+)Id}""")

        /** The route of [entity]: as [manifest] has it, or that of a new entity when it has no operations of it. */
        fun of(
            manifest: JsonNode,
            entity: String,
            plural: String,
        ): ApiRoute {
            val operations = manifest["operations"]?.filter { it["entity"]?.asString() == entity }.orEmpty()
            val list =
                operations
                    .filter { it["operationId"]?.asString().orEmpty().endsWith("List") }
                    .firstNotNullOfOrNull { LIST.find(it["path"]?.asString().orEmpty())?.groupValues?.get(1) }
            val record =
                operations
                    .mapNotNull { RECORD.find(it["path"]?.asString().orEmpty())?.groupValues }
                    .firstOrNull { list == null || it[1] == list }
            return ApiRoute(list ?: record?.get(1) ?: ApiNames.apiPath(plural), record?.get(2) ?: ApiNames.variable(entity))
        }
    }
}
