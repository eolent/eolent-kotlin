package com.eolentislabs.eolent.cli

import java.util.Locale

// What `entity add` writes for the secret fields of an entity (hub spec/settings.md section 2a).

// An empty text is never a secret (it would read as "clear it"), so it is refused; what is given is protected for its row.
internal fun readSecret(
    entity: String,
    field: EntityField,
    source: String,
    id: String,
): String {
    val name = field.name
    val text =
        "Fields.text($source, \"$name\", $entity.MAX_${EntityNames.upperSnake(name)})" +
            ".also { if ($source[\"$name\"] != null && it == null) Fields.invalid(\"$name\") }"
    val protect = "secrets.protect(${entity}Secrets.${EntityNames.upperSnake(name)}, $id, it)"
    return if (field.required) "Fields.required($text, \"$name\").let { $protect }" else "$text?.let { $protect }"
}

/** The columns of the secrets, their beans, and what the API shows instead of the row. */
internal fun secretValues(
    entity: String,
    variable: String,
    fields: List<EntityField>,
): Map<String, String> {
    val secrets = fields.filter { it.type == FieldType.SECRET }
    return mapOf(
        "Respond" to if (secrets.isEmpty()) "" else ".response()",
        "ListRespond" to if (secrets.isEmpty()) "" else ".map { it.response() }",
        "SecretColumns" to
            secrets.joinToString("\n\n") {
                """
                |    val ${EntityNames.upperSnake(it.name)}: SecretColumn =
                |        SecretColumn(
                |            module = MODULE_NAME,
                |            entity = "$entity",
                |            property = "${it.name}",
                |            table = TABLE_NAME,
                |            column = "${it.column}",
                |            tenantColumn = "tenant_id",
                |        )
                """.trimMargin()
            },
        "SecretBeans" to
            secrets.joinToString("\n\n") {
                val constant = EntityNames.upperSnake(it.name)
                "    @Bean\n    fun $variable${it.name.replaceFirstChar { c -> c.uppercase(Locale.ROOT) }}Column(): SecretColumn = " +
                    "${entity}Secrets.$constant"
            },
        "ResponseProperties" to
            fields.joinToString("\n") {
                if (it.type == FieldType.SECRET) "    val ${it.name}IsSet: Boolean," else "    val ${it.name}: ${it.kotlinType},"
            },
        "ResponseArguments" to
            fields.joinToString(", ") {
                when {
                    it.type != FieldType.SECRET -> it.name
                    it.required -> "true"
                    else -> "${it.name} != null"
                }
            },
        "SecretTestBody" to secrets.joinToString { "\"${it.name}\" to ${testSample(it)}" },
        "SecretTestChecks" to
            secrets.joinToString("\n") {
                val constant = EntityNames.upperSnake(it.name)
                """
                |            assertEquals(true, shown["${it.name}IsSet"])
                |            assertFalse("${it.name}" in shown)
                |            assertFalse(${testSample(it)} in created)
                |            assertFalse(${testSample(it)} in logged)
                |            assertFalse(assertNotNull(stored.${it.name}) in logged)
                |            assertNotEquals(${testSample(it)}, stored.${it.name})
                |            assertEquals(${testSample(
                    it,
                )}, secrets.reveal(${entity}Secrets.$constant, stored.id, assertNotNull(stored.${it.name})))
                """.trimMargin()
            },
    )
}

/**
 * What an entity with long text or JSON fields answers its lists with: a list never carries them (hub
 * spec/api-conventions.md section 4), so its items are a class of their own without them. [soft] adds the two values of a deleted record.
 */
internal fun listItemValues(
    entity: String,
    fields: List<EntityField>,
    soft: Boolean,
): Map<String, String> {
    val partial = fields.any { it.unlisted }
    val secrets = fields.any { it.type == FieldType.SECRET }
    val item = if (partial) "${entity}ListItem" else entity
    val respond =
        when {
            partial -> ".map { it.listItem() }"
            secrets -> ".map { it.response() }"
            else -> ""
        }
    val record = if (secrets) "${entity}Record" else entity
    val declaration = if (partial) listItem(entity, fields.filter { !it.unlisted }, soft, record) else ""
    return mapOf("ListType" to item, "ListRespond" to respond, "ListItem" to declaration)
}

private fun listItem(
    entity: String,
    listed: List<EntityField>,
    soft: Boolean,
    record: String,
): String {
    val words = EntityNames.words(entity).joinToString(" ")
    val properties =
        listOf("val id: UUID") +
            listed.map { if (it.type == FieldType.SECRET) "val ${it.name}IsSet: Boolean" else "val ${it.name}: ${it.kotlinType}" } +
            listOf("val version: String", "val createdAt: Instant", "val updatedAt: Instant") +
            if (soft) listOf("val deletedAt: Instant?", "val deletedBy: UUID?") else emptyList()
    val arguments =
        listOf("id = id") +
            listed.map {
                when {
                    it.type != FieldType.SECRET -> "${it.name} = ${it.name}"
                    it.required -> "${it.name}IsSet = true"
                    else -> "${it.name}IsSet = ${it.name} != null"
                }
            } +
            listOf("version = version", "createdAt = createdAt", "updatedAt = updatedAt") +
            if (soft) listOf("deletedAt = deletedAt", "deletedBy = deletedBy") else emptyList()
    val declared = properties.joinToString("") { "    $it,\n" }
    val mapped = arguments.joinToString("") { "        $it,\n" }
    // The template puts it after the last line of the controller: a blank line first, no line end last.
    return listOf(
        "",
        "/** A $words as an item of a list: without the long text and JSON fields, which the read of one $words carries. */",
        "data class ${entity}ListItem(",
        "$declared)",
        "",
        "private fun $record.listItem() =",
        "    ${entity}ListItem(",
        "$mapped    )",
    ).joinToString("\n")
}
