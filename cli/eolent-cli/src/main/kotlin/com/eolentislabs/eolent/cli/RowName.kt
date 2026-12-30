package com.eolentislabs.eolent.cli

import tools.jackson.databind.node.ObjectNode

/**
 * What names a row of an entity, and the parts of its code that depend on it. The first required text field a client writes
 * names a row, else the first optional one; without a text field the key when it is a number, else a short id, the last
 * eight hexadecimal digits of the id. A secret and a server field never name a row.
 */
internal class RowName(
    entity: String,
    fields: List<EntityField>,
    key: EntityKey?,
) {
    /**
     * The text field that names a row, or null when the entity has none; a field of fixed values only when there is no
     * other (`@eolent/web`'s displayOf).
     */
    val text: EntityField? =
        fields.firstOrNull { it.numbered } ?: fields.filter { it.type == FieldType.STRING && !it.server && !it.long }.let { strings ->
            val free = strings.filter { it.values.isEmpty() }.ifEmpty { strings }
            free.firstOrNull { it.required } ?: free.firstOrNull()
        }

    // The key when it names a row without a text field: a number. A guid key (often a reference) says nothing to a person.
    private val numberKey: EntityField? =
        key?.field?.takeIf { text == null && (it.type == FieldType.INT || it.type == FieldType.LONG) }

    // No column names the row.
    private val shortId: Boolean = text == null && numberKey == null

    private val column: EntityField? = text ?: numberKey

    /** What names a row on the wire: the text field, else the number key, else `id` (the short id). */
    val wire: String = column?.name ?: "id"

    // The column the list sorts by besides createdAt: a required text field or the number key. An optional text field
    // filters and searches but does not sort (a page cannot start after a missing value).
    private val sorted: EntityField? = text?.takeIf { it.required } ?: numberKey

    // Free text: the generated test may name its rows with any words.
    private val free: Boolean = text != null && !text.numbered && text.values.isEmpty()

    // The test searches by the value the row shows: a number key, or a field of values that a new row has.
    private val searchShown: Boolean = numberKey != null || (!free && (text?.required == true || text?.default != null))

    private val words = testNames(text?.length ?: EntityField.DEFAULT_LENGTH)
    private val entityWords = EntityNames.words(entity).joinToString(" ")

    /** The size of a list cursor's position: the values of the sort keys and the id. */
    fun positionSize(lookup: Boolean): Int = listOfNotNull("id", "createdAt", sorted?.name, "sortOrder".takeIf { lookup }).size

    fun flags(
        lookup: Boolean,
        create: Boolean,
    ): Set<String> =
        setOfNotNull(
            "TextName".takeIf { text != null },
            "FreeName".takeIf { free },
            "KeyName".takeIf { numberKey != null },
            "ShortName".takeIf { shortId },
            "SortName".takeIf { sorted != null },
            "PlainSortName".takeIf { sorted != null && !lookup },
            "NoSortName".takeIf { sorted == null },
            "RequiredName".takeIf { create && text?.required == true && !text.numbered },
            "SearchShown".takeIf { searchShown },
            "AssertTrue".takeIf { !free },
        )

    fun values(): Map<String, String> = words + listValues() + storeValues() + testValues()

    // The list operation and its position.
    private fun listValues(): Map<String, String> =
        mapOf(
            "display" to column?.name.orEmpty(),
            "displayColumn" to column?.column.orEmpty(),
            "PositionType" to sorted?.type?.kotlin.orEmpty(),
            "PositionArgument" to positionArgument(),
            "PositionHead" to positionHead(),
            "SortableName" to sorted?.let { "\"${it.name}\", " }.orEmpty(),
            "NameFilter" to text?.let { "ListFilter(\"${it.name}\"), " }.orEmpty(),
            "DefaultSort" to
                when {
                    shortId -> "-createdAt"
                    else -> numberKey?.name ?: "createdAt"
                },
            "SortComment" to sortComment(),
        )

    private fun positionArgument(): String =
        when (sorted?.type) {
            FieldType.INT -> "display.toInt()"
            FieldType.LONG -> "display.toLong()"
            else -> "display"
        }

    private fun positionHead(): String {
        val field = sorted ?: return ""
        return if (field.type == FieldType.STRING) "e.${field.name}, " else "e.${field.name}.toString(), "
    }

    private fun sortComment(): String =
        when {
            shortId -> "Newest first, also for a search: a short id says nothing of the order."
            numberKey != null -> "By the $wire that names the rows, so a search lists in that order too."
            else -> "The default order never changes under a client that pages: a renamed $entityWords does not move pages."
        }

    // The comments of the store's query, and the search of the store in memory.
    private fun storeValues(): Map<String, String> =
        mapOf(
            "QueryFilters" to text?.let { "by ${it.name}, " }.orEmpty(),
            "SearchDoc" to
                when {
                    text != null -> "part of the $wire, any case"
                    numberKey != null -> "part of the $wire written as text"
                    else -> "at least four characters of the short id, the last eight hexadecimal digits of the id"
                },
            "MemoryFilterDoc" to if (text == null) "id" else "$wire and id",
            "MemorySearch" to memorySearch(),
        )

    private fun memorySearch(): String =
        when {
            text?.required == true -> "it.$wire.contains(search, ignoreCase = true)"
            text != null -> "it.$wire?.contains(search, ignoreCase = true) == true"
            numberKey != null -> "it.$wire.toString().contains(search, ignoreCase = true)"
            else -> "search.length >= SHORT_SEARCH && it.id.toString().takeLast(8).contains(search, ignoreCase = true)"
        }

    // The parts of the API test: with free text it names and renames its rows, else it sends no name and changes nothing.
    private fun testValues(): Map<String, String> {
        fun plus(word: String): String = if (free) " + (\"$wire\" to \"${words.getValue(word)}\")" else ""

        fun patch(
            value: String,
            type: String = "",
        ): String = if (free) "mapOf$type(\"$wire\" to \"$value\")" else "mapOf<String, Any?>()"
        val asBoss = "asPerson(boss) { ownedRows.update(id, patch) {} }"
        val retitled = words.getValue("TestRetitled")
        return mapOf(
            "CreateAnnotation" to if (free) "" else "        @Suppress(\"UNUSED_PARAMETER\")\n",
            "PlusDisplayArgument" to if (free) " + (\"$wire\" to display)" else "",
            "PlusNone" to plus("TestNone"),
            "PlusValued" to plus("TestValued"),
            "PlusDefaulted" to plus("TestDefaulted"),
            "PlusOrphan" to plus("TestOrphan"),
            "PlusTwin" to plus("TestTwin"),
            "PlusRefused" to plus("TestRefused"),
            "PatchRenamed" to patch(words.getValue("TestRenamed")),
            "PatchX" to patch("x"),
            "PatchTaken" to patch(words.getValue("TestTaken")),
            "OwnedPatch" to patch(retitled, "<String, Any?>"),
            "RetitledCheck" to if (free) "assertEquals(\"$retitled\", $asBoss.$wire)" else "assertNotNull($asBoss)",
            "IsolatedCheck" to isolatedCheck(),
        )
    }

    private fun isolatedCheck(): String =
        if (free) {
            "\"${words.getValue("TestIsolated")}\", assertNotNull(own.responseBody)[\"$wire\"]"
        } else {
            "id, assertNotNull(own.responseBody)[\"id\"]"
        }
}

/**
 * Only an entity without a text field says in its definition what names its rows (its key, or `id` for a short id); with
 * one, the screens choose it from the fields.
 */
internal fun RowName.declareIn(definition: ObjectNode) {
    if (text == null || text.numbered) definition.put("display", wire)
}
