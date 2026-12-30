package com.eolentislabs.eolent.load

/** The files of a load that a person completes in a spreadsheet (`users.csv`, `merge.csv`): RFC 4180. */
internal object LoadCsv {
    private const val FORMULA_STARTS = "=+-@\t\r"

    // A value that a spreadsheet would run as a formula is held back by an apostrophe; so is one that already begins with
    // apostrophes before such a value, or unguard would take one of its own.
    fun guard(value: String): String = if (isHeldBack(value)) "'$value" else value

    // The value that guard held back.
    fun unguard(value: String): String = if (value.length > 1 && value[0] == '\'' && isHeldBack(value)) value.substring(1) else value

    private fun isHeldBack(value: String): Boolean = value.trimStart('\'').firstOrNull()?.let { it in FORMULA_STARTS } == true

    fun line(values: List<String>): String =
        values.joinToString(",", postfix = "\n") { value ->
            if (value.none { it in ",\"\r\n" }) value else "\"" + value.replace("\"", "\"\"") + "\""
        }

    // A spreadsheet may add a byte order mark and end lines with CR LF.
    @Suppress("CyclomaticComplexMethod")
    fun parse(text: String): List<List<String>> {
        val records = mutableListOf<List<String>>()
        var values = mutableListOf<String>()
        val value = StringBuilder()
        var quoted = false
        var i = if (text.startsWith('\uFEFF')) 1 else 0
        while (i < text.length) {
            val c = text[i]
            when {
                quoted && c != '"' -> {
                    value.append(c)
                }

                quoted && text.getOrNull(i + 1) == '"' -> {
                    value.append(text[++i])
                }

                quoted -> {
                    quoted = false
                }

                c == '"' -> {
                    quoted = true
                }

                c == ',' || c == '\n' -> {
                    values.add(value.toString())
                    value.clear()
                    if (c == '\n') {
                        records.add(values)
                        values = mutableListOf()
                    }
                }

                c != '\r' -> {
                    value.append(c)
                }
            }
            i++
        }
        if (value.isNotEmpty() || values.isNotEmpty()) {
            values.add(value.toString())
            records.add(values)
        }
        return records.filter { it != listOf("") }
    }
}
