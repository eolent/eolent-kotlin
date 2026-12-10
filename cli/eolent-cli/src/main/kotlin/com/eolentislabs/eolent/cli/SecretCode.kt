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
