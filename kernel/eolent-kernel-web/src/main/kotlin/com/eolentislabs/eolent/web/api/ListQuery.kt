package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.persistence.ValueFilter
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** The type of a filterable property; values are parsed and checked before a module sees them. */
public enum class ListFilterType {
    TEXT,
    UUID,
    DATE_TIME,

    /** A whole number of 64 bits ([Long]). */
    INTEGER,
    BOOLEAN,

    /** A whole number of 32 bits ([Int]). */
    WHOLE_NUMBER,

    /** A decimal number ([java.math.BigDecimal]). */
    NUMBER,

    /** A date without a time ([java.time.LocalDate]). */
    DATE,
}

/** A property a list operation can filter by: equality, and with [range] also `gte`, `gt`, `lte` and `lt`. */
@Target()
@Retention(AnnotationRetention.RUNTIME)
public annotation class ListFilter(
    val name: String,
    val type: ListFilterType = ListFilterType.TEXT,
    val range: Boolean = false,
)

/**
 * Marks a list operation (hub `spec/api-conventions.md` section 5) and declares what it filters and sorts by
 * (`x-eolent-filterable`, `x-eolent-sortable`) and whether `q` is accepted (`x-eolent-searchable`). The handler takes a
 * [ListRequest] parameter, parsed and checked from the query string, and answers with a [ListPage].
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class EolentList(
    val filters: Array<ListFilter> = [],
    val sortable: Array<String> = [],
    /** The order when the request names none, in the syntax of `sort`, for example `-createdAt`. */
    val defaultSort: String,
    val searchable: Boolean = false,
    /** The entity has translated texts: the operation takes `language` (hub `spec/content-languages.md`). */
    val translated: Boolean = false,
)

/** One sort key. */
public data class ListSort(
    val property: String,
    val descending: Boolean,
) {
    override fun toString(): String = if (descending) "-$property" else property
}

/** A range bound of a filter: [operator] is `gte`, `gt`, `lte` or `lt`. */
public data class ListRange(
    val property: String,
    val operator: String,
    val value: Any,
)

/** A list request, parsed and checked. */
public data class ListRequest(
    /** The page size, 1 to 200. */
    val limit: Int = ListQueryParser.DEFAULT_LIMIT,
    /** The position after which this page starts, from the cursor of the previous page; empty for the first page. */
    val after: List<String> = emptyList(),
    /** The sort keys, never empty. */
    val sort: List<ListSort>,
    /** The equality filters: each property and the values it may have (any of). */
    val equal: Map<String, List<Any>> = emptyMap(),
    val ranges: List<ListRange> = emptyList(),
    /** The free-text search, when the operation declares it. */
    val search: String? = null,
    val includeTotal: Boolean = false,
) {
    /**
     * The filter of [property] as a [ValueFilter] of the type its declaration parses to, or null when the request does
     * not filter by it.
     */
    public inline fun <reified T : Any> valueFilter(property: String): ValueFilter<T>? {
        val bounds = ranges.filter { it.property == property }.associate { it.operator to it.value as T }
        val anyOf = equal[property].orEmpty().map { it as T }
        if (anyOf.isEmpty() && bounds.isEmpty()) return null
        return ValueFilter(anyOf, bounds["gte"], bounds["gt"], bounds["lte"], bounds["lt"])
    }

    /** What a cursor is bound to: the order, the filters and the search. A cursor of one is not accepted under another. */
    val cursorScope: String
        get() {
            // Canonical JSON: values are quoted and escaped, so two different requests never give the same scope.
            val scope = SCOPE_MAPPER.createObjectNode()
            scope.putArray("sort").apply { sort.forEach { add(it.toString()) } }
            val filters = scope.putObject("equal")
            equal.toSortedMap().forEach { (name, values) -> filters.putArray(name).apply { values.forEach { add(it.toString()) } } }
            val bounds = scope.putArray("ranges")
            ranges.sortedWith(compareBy({ it.property }, { it.operator })).forEach {
                bounds
                    .addObject()
                    .put("p", it.property)
                    .put("o", it.operator)
                    .put("v", it.value.toString())
            }
            search?.let { scope.put("q", it) }
            return SCOPE_MAPPER.writeValueAsString(scope)
        }

    private companion object {
        val SCOPE_MAPPER: tools.jackson.databind.json.JsonMapper =
            tools.jackson.databind.json.JsonMapper
                .builder()
                .build()
    }
}

/** A page of a list (hub `spec/api-conventions.md` section 5). */
public data class ListPage<T>(
    val items: List<T>,
    /** Null on the last page. */
    val nextCursor: String?,
    /** Present only when the request set `includeTotal=true`. */
    @get:com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    val totalCount: Long? = null,
)

/** Parses `limit`, `sort`, `includeTotal`, `q` and `filter[...]` against what the operation declares. */
public object ListQueryParser {
    public const val DEFAULT_LIMIT: Int = 50
    public const val MAX_LIMIT: Int = 200
    private val FILTER = Regex("filter\\[([A-Za-z][A-Za-z0-9.]*)](?:\\[(gte|gt|lte|lt)])?")
    private val DECIMAL = Regex("-?[0-9]{1,38}(\\.[0-9]{1,38})?")
    private val KNOWN = setOf("limit", "cursor", "sort", "q", "includeTotal")

    /**
     * Parses [parameters] (the query string, each name with its values) against [spec]. The cursor is decoded
     * separately, by [ListCursors], because it is bound to the result of this parse.
     *
     * @throws ValidationException `400 Eolent.Validation` with an item for each parameter that is not valid: a property
     *   that is not declared, a value of the wrong type, a limit out of range.
     */
    public fun parse(
        parameters: Map<String, List<String>>,
        spec: EolentList,
    ): ListRequest {
        val problems = mutableListOf<ValidationItem>()
        val limit = limit(single(parameters, "limit", problems), problems)
        val sort = sort(single(parameters, "sort", problems), spec, problems)
        val includeTotal =
            when (val value = single(parameters, "includeTotal", problems)) {
                null, "false" -> false
                "true" -> true
                else -> invalid("includeTotal", problems, false)
            }
        val search =
            single(parameters, "q", problems)?.let { q ->
                if (spec.searchable) q else problems.add(item(PlatformErrors.Items.UNKNOWN_VALUE, "q")).let { null }
            }
        if (spec.translated) ContentLanguageParameter.problem(parameters)?.let(problems::add)
        val filters = filters(if (spec.translated) parameters - ContentLanguageParameter.NAME else parameters, spec, problems)
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return ListRequest(limit, emptyList(), sort, filters.first, filters.second, search, includeTotal)
    }

    private fun single(
        parameters: Map<String, List<String>>,
        name: String,
        problems: MutableList<ValidationItem>,
    ): String? {
        val values = parameters[name] ?: return null
        if (values.size != 1) problems += item(PlatformErrors.Items.INVALID, name)
        return values.first()
    }

    private fun limit(
        text: String?,
        problems: MutableList<ValidationItem>,
    ): Int {
        if (text == null) return DEFAULT_LIMIT
        val value = text.takeIf { it.isNotEmpty() && it.all(::isAsciiDigit) }?.toIntOrNull()
        return when {
            value == null && text.isNotEmpty() && text.all(::isAsciiDigit) -> outOfRange("limit", problems)
            value == null -> invalid("limit", problems, DEFAULT_LIMIT)
            value !in 1..MAX_LIMIT -> outOfRange("limit", problems)
            else -> value
        }
    }

    /** The problems of a declaration, checked at startup: a default order of undeclared or repeated properties, repeated names. */
    public fun problems(spec: EolentList): List<String> {
        val keys = spec.defaultSort.split(',').map { it.trim().removePrefix("-") }
        return listOfNotNull(
            "the default sort ${spec.defaultSort} names a property that is not sortable"
                .takeIf { keys.any { it !in spec.sortable } || keys.distinct().size != keys.size },
            "a filter is declared twice".takeIf {
                spec.filters
                    .map { it.name }
                    .distinct()
                    .size != spec.filters.size
            },
            "a sortable property is declared twice".takeIf { spec.sortable.distinct().size != spec.sortable.size },
        )
    }

    private fun sort(
        text: String?,
        spec: EolentList,
        problems: MutableList<ValidationItem>,
    ): List<ListSort> {
        val keys = (text ?: spec.defaultSort).split(',').map { it.trim() }
        val sort = keys.map { ListSort(it.removePrefix("-"), it.startsWith("-")) }
        val unknown =
            sort.any { it.property.isEmpty() || it.property !in spec.sortable } || sort.distinctBy { it.property }.size != sort.size
        if (text != null && unknown) problems += item(PlatformErrors.Items.UNKNOWN_VALUE, "sort")
        check(text != null || !unknown) { "The default sort ${spec.defaultSort} names a property that is not sortable." }
        return sort
    }

    private fun filters(
        parameters: Map<String, List<String>>,
        spec: EolentList,
        problems: MutableList<ValidationItem>,
    ): Pair<Map<String, List<Any>>, List<ListRange>> {
        val equal = linkedMapOf<String, List<Any>>()
        val ranges = mutableListOf<ListRange>()
        for ((name, values) in parameters.filterKeys { it !in KNOWN }) {
            when (val parsed = filter(name, values, spec)) {
                is ValidationItem -> problems += parsed
                is ListRange -> ranges += parsed
                is Pair<*, *> -> equal[parsed.first as String] = (parsed.second as List<*>).filterNotNull()
            }
        }
        return equal to ranges
    }

    // One filter parameter: an equality filter (the property and its values), a range, or the problem with it.
    private fun filter(
        name: String,
        values: List<String>,
        spec: EolentList,
    ): Any {
        val match = FILTER.matchEntire(name)
        val filter = match?.let { m -> spec.filters.firstOrNull { it.name == m.groupValues[1] } }
        val operator = match?.groupValues?.get(2).orEmpty()
        if (filter == null || (operator.isNotEmpty() && !filter.range)) return item(PlatformErrors.Items.UNKNOWN_VALUE, name)
        val parts = values.singleOrNull()?.let { if (operator.isEmpty()) it.split(',') else listOf(it) }
        val parsed = parts?.map { value(it, filter.type) }
        if (parsed == null || parsed.any { it == null }) return item(PlatformErrors.Items.INVALID, name)
        return if (operator.isEmpty()) filter.name to parsed else ListRange(filter.name, operator, parsed.single()!!)
    }

    private fun value(
        text: String,
        type: ListFilterType,
    ): Any? =
        when (type) {
            ListFilterType.TEXT -> {
                text
            }

            ListFilterType.UUID -> {
                runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() }
            }

            ListFilterType.DATE_TIME -> {
                dateTime(text)
            }

            // An optional minus and ASCII digits: toLongOrNull alone takes other scripts' digits and a leading plus.
            ListFilterType.INTEGER -> {
                wholeNumber(text)?.toLongOrNull()
            }

            ListFilterType.BOOLEAN -> {
                text.toBooleanStrictOrNull()
            }

            ListFilterType.WHOLE_NUMBER -> {
                wholeNumber(text)?.toIntOrNull()
            }

            ListFilterType.NUMBER -> {
                text.takeIf { DECIMAL.matches(it) }?.toBigDecimalOrNull()
            }

            ListFilterType.DATE -> {
                date(text)
            }
        }
}

// The text when it is an optional minus and ASCII digits.
private fun wholeNumber(text: String): String? =
    text.takeIf { t ->
        t.removePrefix("-").let { it.isNotEmpty() && it.all(::isAsciiDigit) }
    }

private fun date(text: String): LocalDate? =
    try {
        LocalDate.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }

private fun dateTime(text: String): Instant? =
    try {
        Instant.parse(text)
    } catch (_: DateTimeParseException) {
        null
    }

private fun item(
    code: ErrorCode,
    parameter: String,
) = ValidationItem(code, ProblemLocation.Parameter(parameter))

private fun <T> invalid(
    parameter: String,
    problems: MutableList<ValidationItem>,
    fallback: T,
): T {
    problems += item(PlatformErrors.Items.INVALID, parameter)
    return fallback
}

private fun outOfRange(
    parameter: String,
    problems: MutableList<ValidationItem>,
): Int {
    problems += item(PlatformErrors.Items.OUT_OF_RANGE, parameter)
    return ListQueryParser.DEFAULT_LIMIT
}

// Only 0 to 9: Char.isDigit would also accept digits of other scripts, which no number parser here reads.
private fun isAsciiDigit(c: Char): Boolean = c in '0'..'9'
