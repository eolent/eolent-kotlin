package com.eolentislabs.eolent.cli

/**
 * The values of the template of the loading operation of lines (hub spec/load.md section 5.5): its request and how the
 * request is read, every field, the server ones too, as a save reads them.
 */
internal object LinesLoading {
    fun values(shape: LinesShape): Map<String, String> {
        val code = EntityCode(shape.line, shape.fields, shape.route)
        return mapOf(
            "LoadProperties" to shape.fields.joinToString("\n", transform = ::property),
            "LoadValues" to shape.fields.joinToString(transform = ::value),
            "LoadReads" to shape.fields.joinToString("\n") { read(code, it) },
            "LoadArguments" to shape.fields.joinToString("\n") { "            ${it.name} = ${it.name}Value," },
            "LoadReferenceChecks" to shape.fields.filter { it.reference != null }.joinToString("\n") { check(shape, it) },
            "LoadFirst" to number(shape.total?.first),
            "LoadSecond" to number(shape.total?.second),
        )
    }

    // Null leaves a default, or what a server field starts at, to the module.
    private fun nullable(field: EntityField): Boolean = !field.required || field.server || field.default != null

    private fun property(field: EntityField): String {
        val notes =
            listOfNotNull(
                field.reference?.let { "    // ref $it\n" },
                "    // one of ${field.values.joinToString("|")}\n".takeIf { field.values.isNotEmpty() },
            ).joinToString("")
        return "$notes    val ${field.name}: ${field.type.kotlin}${if (nullable(field)) "?" else ""},"
    }

    // What the readers of a body take: a date, a moment and an id as text.
    private fun value(field: EntityField): String {
        val text = field.type == FieldType.DATE || field.type == FieldType.DATETIME || field.type == FieldType.GUID
        val value = if (!text) "load.${field.name}" else "load.${field.name}${if (nullable(field)) "?" else ""}.toString()"
        return "\"${field.name}\" to $value"
    }

    private fun read(
        code: EntityCode,
        field: EntityField,
    ): String {
        if (!field.server) return "        val ${field.name}Value = ${code.read(field, "line", create = true)}"
        val sent = code.read(field.copy(required = false, default = null), "line")
        val start = KeyCode.serverStart(field)
        val otherwise = if (start == "null") "before?.${field.name}" else "before?.${field.name} ?: $start"
        return "        val ${field.name}Value = $sent ?: $otherwise"
    }

    private fun check(
        shape: LinesShape,
        field: EntityField,
    ): String {
        val value = "${shape.route.variable}.${field.name}"
        val missing = "if (!store.exists${field.reference}"
        return if (field.required) {
            "        $missing($value)) Fields.invalid(\"${field.name}\")"
        } else {
            "        $value?.let { $missing(it)) Fields.invalid(\"${field.name}\") }"
        }
    }

    private fun number(field: EntityField?): String =
        field?.let { if (it.type == FieldType.DECIMAL) "it.${it.name}" else "it.${it.name}.toBigDecimal()" }.orEmpty()
}
