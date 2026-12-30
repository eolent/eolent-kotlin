package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import java.util.Locale

/** How an entity's name appears in the API and in the code, and how an entity that exists already has it. */
internal object ApiNames {
    // Where a word of a PascalCase name begins: after a small letter or a digit, and before the last capital of an
    // abbreviation (VATRate is VAT and Rate). eolent-dotnet has the same expression, so both give the same path.
    private val wordStart = Regex("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")

    /** The path segment of a new entity with this plural: lower case, a hyphen between the words (api-conventions 2). */
    fun apiPath(plural: String): String = plural.split(wordStart).joinToString("-").lowercase(Locale.ROOT)

    /** The camelCase name of a new entity: its variable in the code, and with `Id` the id in the path of a record. */
    fun variable(entity: String): String {
        val head = entity.split(wordStart).first()
        return head.lowercase(Locale.ROOT) + entity.substring(head.length)
    }

    /**
     * The name an entity that exists has, from the id in the path of its records in [manifest]: an entity made by an
     * earlier release keeps it (`vATRate`).
     */
    fun variable(
        manifest: JsonNode,
        entity: String,
    ): String =
        manifest["operations"]
            ?.filter { it["entity"]?.asString() == entity }
            ?.firstNotNullOfOrNull { ITEM.find(it["path"]?.asString().orEmpty())?.groupValues?.get(1) }
            ?: variable(entity)

    private val ITEM = Regex("""^/api/v1/[a-z0-9-]+/\{([A-Za-z0-9]+)Id}""")

    fun idParam(entity: String): String = variable(entity) + "Id"
}
