package com.eolentislabs.eolent.cli

/** Which fields a list can be sorted and filtered by (`sortable`, `filterable`). */
internal object FieldQueries {
    private const val MAX_SORT_LENGTH = 500

    /**
     * The fields of [fields] marked by `--sortable` and `--filterable`, or the problem of a name that is no field or
     * of a field that cannot be one.
     */
    fun markQueried(
        fields: List<EntityField>,
        sortable: List<String>,
        filterable: List<String>,
    ): Pair<List<EntityField>, String?> {
        for ((option, names) in listOf("sortable" to sortable, "filterable" to filterable)) {
            val unknown = names.firstOrNull { name -> fields.none { it.name.equals(name, ignoreCase = true) } }
            if (unknown != null) {
                return emptyList<EntityField>() to
                    "--$option $unknown names no field of the entity; give the field with --field too (or mark it with " +
                    "the field option $option: --field $unknown:date:$option)"
            }
        }
        val marked =
            fields.map { field ->
                field.copy(
                    sortable = field.sortable || sortable.any { it.equals(field.name, ignoreCase = true) },
                    filterable = field.filterable || filterable.any { it.equals(field.name, ignoreCase = true) },
                )
            }
        val problem = marked.firstNotNullOfOrNull(::problem)
        return if (problem == null) marked to null else emptyList<EntityField>() to problem
    }

    /**
     * Whether a list is sorted by the field without being asked (the field that names a row): every row has a value of
     * it, short enough for a cursor. A field that may be empty is sorted by only when `sortable` asks for it (its empty
     * values come last), so that no list gets a sort, and its index, that nobody asked for. Whether a field can be
     * sorted by at all is [sortProblem].
     */
    fun canSort(field: EntityField): Boolean = field.required && sortProblem(field) == null

    fun problem(field: EntityField): String? =
        (if (field.sortable) sortProblem(field) else null) ?: (if (field.filterable) filterProblem(field) else null)

    private fun sortProblem(field: EntityField): String? {
        val why =
            when {
                field.type == FieldType.SECRET || field.type == FieldType.JSON || field.long -> {
                    "a list is not sorted by a secret, a JSON field or long text"
                }

                field.type == FieldType.BOOL || field.type == FieldType.GUID -> {
                    "a yes-or-no or an id gives no order a person can use"
                }

                field.type == FieldType.STRING && field.length > MAX_SORT_LENGTH -> {
                    "a text of more than $MAX_SORT_LENGTH characters does not fit into a cursor"
                }

                else -> {
                    return null
                }
            }
        return "\"${field.name}\" cannot be sortable: $why"
    }

    // A filter has an index, and an entry of an index holds only so much.
    private fun filterProblem(field: EntityField): String? {
        val why =
            when {
                field.type == FieldType.SECRET || field.type == FieldType.JSON || field.long -> {
                    "a list is not filtered by a secret, a JSON field or long text"
                }

                field.type == FieldType.STRING && field.length > MAX_SORT_LENGTH -> {
                    "a text of more than $MAX_SORT_LENGTH characters does not fit into an index"
                }

                else -> {
                    return null
                }
            }
        return "\"${field.name}\" cannot be filterable: $why"
    }
}
