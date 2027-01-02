package com.eolentislabs.eolent.load

/**
 * The columns a part of the mapping reads from one table of its own, without a join: the old changes (hub `spec/load.md`
 * section 7.2) and the old files (section 11.2). A column may be written with the name of the table.
 */
internal class LoadOneTable(
    private val mapping: LoadMapping,
    val from: String,
    private val where: String,
    private val what: String,
    private val problems: MutableList<String>,
) {
    private val selected = mutableListOf<LoadColumn>()

    /** The position of each column name, as the mapping writes it, in a row. */
    val columns = LinkedHashMap<String, Int>()

    /** How many columns are named so far. */
    val size: Int get() = selected.size

    fun column(name: String) {
        if (name in columns) return
        val column = name.removePrefix("$from.")
        if ('.' in column) {
            problems += "$where: the column \"$name\" is of another table; $what are read from one"
        } else if (secret(column)) {
            problems += "$where: the column \"$name\" is secret and is never read"
        }
        // The same column written with and without its table is read once.
        val wanted = LoadColumn(null, column)
        columns[name] = selected.indexOf(wanted).takeIf { it >= 0 } ?: selected.size.also { selected += wanted }
    }

    fun read(keyLength: Int): LoadRead = LoadRead(from, null, emptyList(), selected, keyLength) { secret(it) }

    private fun secret(column: String): Boolean = LoadPlan.isSecretName(column) || "$from.$column" in mapping.secretColumns
}

/** Whether the legacy identifiers of a table of changes or files fit (section 8.1). */
internal fun checkPrefix(
    source: String,
    from: String,
    where: String,
    problems: MutableList<String>,
) {
    if ("$source:$from:".length > LegacyIds.MAX_PREFIX_LENGTH) {
        problems += "$where: \"$source:$from:\" is longer than ${LegacyIds.MAX_PREFIX_LENGTH} characters"
    }
}
