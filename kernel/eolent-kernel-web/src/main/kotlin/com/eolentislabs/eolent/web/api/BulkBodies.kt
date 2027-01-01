package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.HandlerMapping
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * The body of an operation over many records, checked as a whole (hub `spec/many-rows.md` section 2): what is wrong with a
 * record is in the answer, what is wrong here refuses the request.
 */
public class BulkBodies(
    private val mapper: JsonMapper,
    /** The most records of one request (`eolent.bulk.max-records`). */
    private val maxRecords: Int = BulkEndpoints.DEFAULT_MAX_RECORDS,
) {
    init {
        require(maxRecords in 1..BulkEndpoints.HIGHEST_MAX_RECORDS) {
            "eolent.bulk.max-records is between 1 and ${BulkEndpoints.HIGHEST_MAX_RECORDS}, not $maxRecords."
        }
    }

    /** The items and the values of `set` of the request; `set` is empty for an operation that takes none. */
    public fun read(request: HttpServletRequest): Pair<List<BulkItem>, Map<String, Any?>> {
        val listed = listed(request)
        val body = tree(request)
        val problems = mutableListOf<ValidationItem>()
        val items = items(ImportEndpoints.property(body, "items"), problems)
        val set = if (listed.isEmpty()) emptyMap() else set(ImportEndpoints.property(body, "set"), listed, problems)
        if (problems.isNotEmpty()) throw ValidationException(problems)
        return items to set
    }

    private fun listed(request: HttpServletRequest): Map<String, BulkType> {
        val handler = request.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE) as? HandlerMethod
        val mark = checkNotNull(handler?.getMethodAnnotation(EolentBulk::class.java)) { "The handler is not marked @EolentBulk." }
        return mark.set.associate { it.name to it.type }
    }

    private fun tree(request: HttpServletRequest): ObjectNode {
        requireJson(request)
        val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
        if (bytes.size > MAX_BODY_BYTES) throw PlatformException(PlatformErrors.PAYLOAD_TOO_LARGE, "The body is too large.")
        val body =
            try {
                mapper.readTree(bytes)
            } catch (
                @Suppress("SwallowedException") malformed: JacksonException,
            ) {
                null
            }
        return body as? ObjectNode ?: throw ValidationException.of(PlatformErrors.Items.MALFORMED, ProblemLocation.Request)
    }

    private fun requireJson(request: HttpServletRequest) {
        val type =
            request.contentType
                ?.substringBefore(';')
                ?.trim()
                ?.lowercase()
        if (type == null || !(type == "application/json" || type.endsWith("+json"))) {
            throw PlatformException(PlatformErrors.forStatus(UNSUPPORTED_MEDIA_TYPE), "The body is JSON.")
        }
    }

    private fun items(
        source: JsonNode?,
        problems: MutableList<ValidationItem>,
    ): List<BulkItem> {
        val wrong =
            when {
                absent(source) -> PlatformErrors.Items.REQUIRED
                source?.isArray != true -> PlatformErrors.Items.INVALID
                source.size() > maxRecords -> PlatformErrors.Items.OUT_OF_RANGE
                source.values().any { it !is ObjectNode } -> PlatformErrors.Items.INVALID
                else -> null
            }
        if (wrong != null) {
            problems += problem(wrong, "/items")
            return emptyList()
        }
        val found = problems.size
        val items =
            checkNotNull(source).values().mapIndexed { index, item ->
                BulkItem(
                    text(item, "id", index, problems).orEmpty(),
                    text(item, "version", index, problems),
                )
            }
        if (problems.size == found) repeated(items, problems)
        return items
    }

    private fun absent(source: JsonNode?): Boolean = source == null || source.isNull || (source.isArray && source.isEmpty)

    private fun repeated(
        items: List<BulkItem>,
        problems: MutableList<ValidationItem>,
    ) {
        val twice =
            items
                .groupingBy { it.id.lowercase() }
                .eachCount()
                .filterValues { it > 1 }
                .keys
        items.forEachIndexed { index, item ->
            if (item.id.lowercase() in twice) problems += problem(DUPLICATE, "/items/$index/id")
        }
    }

    private fun text(
        item: JsonNode,
        name: String,
        index: Int,
        problems: MutableList<ValidationItem>,
    ): String? {
        val value = ImportEndpoints.property(item, name)
        val wrong =
            when {
                value == null || value.isNull || (value.isString && value.stringValue().isEmpty()) -> PlatformErrors.Items.REQUIRED
                !value.isString -> PlatformErrors.Items.INVALID
                else -> return value.stringValue()
            }
        problems += problem(wrong, "/items/$index/$name")
        return null
    }

    // Only listed properties, each of its type; what the values may be is the update's to say, record by record.
    private fun set(
        source: JsonNode?,
        listed: Map<String, BulkType>,
        problems: MutableList<ValidationItem>,
    ): Map<String, Any?> {
        if (absent(source) || (source is ObjectNode && source.isEmpty)) {
            problems += problem(PlatformErrors.Items.REQUIRED, "/set")
            return emptyMap()
        }
        if (source !is ObjectNode) {
            problems += problem(PlatformErrors.Items.INVALID, "/set")
            return emptyMap()
        }
        for ((name, value) in source.properties()) {
            val pointer = "/set/" + name.replace("~", "~0").replace("/", "~1")
            val declared = listed[name]
            if (declared == null) {
                problems += problem(UNKNOWN_VALUE, pointer)
            } else if (!value.isNull && !fits(value, declared)) {
                problems += problem(PlatformErrors.Items.INVALID, pointer)
            }
        }
        @Suppress("UNCHECKED_CAST")
        return mapper.treeToValue(source, Map::class.java) as Map<String, Any?>
    }

    private fun fits(
        value: JsonNode,
        type: BulkType,
    ): Boolean =
        when (type) {
            BulkType.STRING -> value.isString
            BulkType.INTEGER -> value.isIntegralNumber
            BulkType.NUMBER -> value.isNumber
            BulkType.BOOLEAN -> value.isBoolean
        }

    private fun problem(
        code: ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))

    private companion object {
        const val MAX_BODY_BYTES = 1_000_000
        const val UNSUPPORTED_MEDIA_TYPE = 415
        val DUPLICATE = ErrorCode("Eolent.Validation.Duplicate")
        val UNKNOWN_VALUE = ErrorCode("Eolent.Validation.UnknownValue")
    }
}
