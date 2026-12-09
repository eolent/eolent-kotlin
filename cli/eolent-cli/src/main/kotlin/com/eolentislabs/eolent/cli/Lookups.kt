package com.eolentislabs.eolent.cli

/**
 * A lookup entity (`--lookup`): a list a tenant manages (a priority, a category), referred to from other entities and
 * shown in their forms as a select of all its rows ordered by `sortOrder`. Its fields are fixed: `name` (names the rows),
 * `code` and `sortOrder`. Its starting rows (`--row Code[=Name]`, in that order) are a tenant seed of the kernel: every tenant gets them.
 */
internal object Lookups {
    const val NAME_LENGTH = 100
    const val CODE_LENGTH = 50

    /** The step between the sortOrder of two starting rows, so a row fits in between later. */
    const val SORT_STEP = 10

    /** The fields of a lookup; `name` first, so it names the rows on both sides (the CLI and `@eolent/web`). */
    val FIELDS =
        listOf(
            EntityField("name", FieldType.STRING, required = true, length = NAME_LENGTH),
            EntityField("code", FieldType.STRING, required = true, length = CODE_LENGTH),
            EntityField("sortOrder", FieldType.INT, required = true),
        )

    private val CODE = Regex("^[A-Z][A-Za-z0-9]*$")

    /** The starting rows of `--row Code[=Name]`, as code and name, or the problem. */
    fun rows(texts: List<String>): Pair<List<Pair<String, String>>, String?> {
        val rows = mutableListOf<Pair<String, String>>()
        for (text in texts) {
            val code = text.substringBefore('=')
            val name = if ('=' in text) text.substringAfter('=').trim() else ValueMessages.label(code)
            val problem =
                when {
                    !code.matches(CODE) || code.length > CODE_LENGTH -> {
                        "the row \"$text\" is Code[=Name], the code PascalCase and at most $CODE_LENGTH characters"
                    }

                    name.isEmpty() || name.length > NAME_LENGTH -> {
                        "the name of the row \"$code\" is 1 to $NAME_LENGTH characters"
                    }

                    rows.any { it.first == code } -> {
                        "the row \"$code\" is given twice"
                    }

                    else -> {
                        null
                    }
                }
            if (problem != null) return emptyList<Pair<String, String>>() to problem
            rows += code to name
        }
        return rows to null
    }

    /** The template values of the starting rows: one `mapOf(...)` line each, and the codes as the test expects them. */
    fun values(rows: List<Pair<String, String>>): Map<String, String> =
        mapOf(
            "StartingRows" to
                rows
                    .mapIndexed { i, (code, name) ->
                        val order = (i + 1) * SORT_STEP
                        """                mapOf<String, Any?>("code" to "$code", "name" to "${kotlinText(
                            name,
                        )}", "sortOrder" to $order),"""
                    }.joinToString("\n"),
            "StartingCodes" to rows.joinToString(", ") { "\"${it.first}\"" },
        )

    // A name inside a Kotlin string literal.
    private fun kotlinText(text: String): String = text.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$")
}
