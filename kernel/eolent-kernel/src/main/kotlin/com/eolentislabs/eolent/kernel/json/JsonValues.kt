package com.eolentislabs.eolent.kernel.json

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import kotlin.math.abs
import kotlin.math.truncate

/** A JSON tree as a JSON field keeps it, or null for what it cannot keep. */
internal object JsonValues {
    private const val LARGEST_WHOLE = 9_007_199_254_740_992L
    private val NODES = JsonNodeFactory.instance

    fun node(
        value: JsonNode,
        depth: Int,
    ): JsonNode? =
        when {
            value.isObject -> objectNode(value, depth)
            value.isArray -> arrayNode(value, depth)
            value.isString -> value.takeIf { isStorable(it.asString()) }
            value.isNumber -> number(value)
            value.isBoolean || value.isNull -> value
            else -> null
        }

    private fun objectNode(
        value: JsonNode,
        depth: Int,
    ): JsonNode? {
        if (depth > JsonField.MAX_DEPTH) return null
        val result = NODES.objectNode()
        for ((name, member) in value.properties()) {
            val kept = if (isStorable(name)) node(member, depth + 1) else null
            result.set(name, kept ?: return null)
        }
        return result
    }

    private fun arrayNode(
        value: JsonNode,
        depth: Int,
    ): JsonNode? {
        if (depth > JsonField.MAX_DEPTH) return null
        val result = NODES.arrayNode()
        for (item in value.values()) result.add(node(item, depth + 1) ?: return null)
        return result
    }

    // Whole numbers within 2^53 are written as whole numbers, so 1 and 1.0 are one value; every other number is a double.
    private fun number(value: JsonNode): JsonNode? {
        if (value.isIntegralNumber && value.canConvertToLong()) {
            val whole = value.longValue()
            if (whole in -LARGEST_WHOLE..LARGEST_WHOLE) return NODES.numberNode(whole)
        }
        val number = value.asDouble()
        return when {
            !number.isFinite() -> null
            number == truncate(number) && abs(number) <= LARGEST_WHOLE.toDouble() -> NODES.numberNode(number.toLong())
            else -> NODES.numberNode(number)
        }
    }

    // Neither U+0000 nor half of a surrogate pair: the database keeps neither.
    private fun isStorable(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\u0000' || c.isLowSurrogate()) return false
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return false
                i++
            }
            i++
        }
        return true
    }
}
