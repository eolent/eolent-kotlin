package com.eolentislabs.eolent.load

import tools.jackson.core.JacksonException
import tools.jackson.core.json.JsonReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal

// load/accepted.json: the differences a person has accepted, each with its exact amount or its row, and why. A rejected
// row is named with the code of its rejection, a conflict without one (spec/load.md section 12.2). A line that matches
// nothing accepts nothing and is listed.
internal class LoadAccepted private constructor(
    private val lines: List<Line>,
) {
    private class Line(
        val check: String?,
        val group: String?,
        val difference: BigDecimal?,
        val entity: String?,
        val legacyId: String?,
        val code: String?,
        val reason: String,
    ) {
        var used = false
    }

    fun sum(
        check: String,
        group: String?,
        source: BigDecimal,
        target: BigDecimal,
        expected: String?,
        merged: BigDecimal = BigDecimal.ZERO,
    ): LoadReportSum {
        val difference = target - source
        val line =
            if (difference.signum() == 0) {
                null
            } else {
                lines.firstOrNull { it.check == check && it.group == group && it.difference?.compareTo(difference) == 0 }
            }
        return LoadReportSum(
            check,
            group,
            text(source),
            text(target),
            text(difference),
            use(line),
            line?.reason,
            expected,
            text(merged),
        )
    }

    fun rejected(
        entity: String,
        legacyId: String,
        field: String?,
        code: String,
    ): LoadReportRow {
        val line = row(entity, legacyId, code)
        return LoadReportRow(entity, legacyId, field, code, use(line), line?.reason)
    }

    fun conflict(
        entity: String,
        legacyId: String,
    ): LoadReportConflict {
        val line = row(entity, legacyId, null)
        return LoadReportConflict(entity, legacyId, use(line), line?.reason)
    }

    fun unused(): List<LoadReportListed> =
        lines
            .filter { !it.used }
            .map { LoadReportListed(it.entity ?: it.check.orEmpty(), it.legacyId ?: it.group.orEmpty(), "unused-acceptance") }

    // A row without a usable key has no name, so nothing can accept it.
    private fun row(
        entity: String,
        legacyId: String,
        code: String?,
    ): Line? =
        if (legacyId.isEmpty()) {
            null
        } else {
            lines.firstOrNull { it.entity == entity && it.legacyId == legacyId && it.code == code }
        }

    private fun use(line: Line?): Boolean {
        line?.used = true
        return line != null
    }

    companion object {
        private const val WRONG =
            """The accepted differences are an array of lines, each with a "reason" and either "check", "group" and """ +
                """"difference", or "entity" and "legacyId", with the "code" of a rejected row"""
        private const val AS_TEXT = "$WRONG, all as text."
        private val DECIMAL = Regex("[+-]?(\\d+(\\.\\d*)?|\\.\\d+)")
        private val OF_CHECK = setOf("reason", "check", "group", "difference")
        private val OF_ROW = setOf("reason", "entity", "legacyId", "code")
        private val MAPPER: JsonMapper = JsonMapper.builder().enable(JsonReadFeature.ALLOW_JAVA_COMMENTS).build()

        fun text(value: BigDecimal): String = if (value.signum() == 0) "0" else value.stripTrailingZeros().toPlainString()

        fun parse(json: String?): LoadAccepted {
            if (json == null) return LoadAccepted(emptyList())
            val root =
                try {
                    MAPPER.readTree(json)
                } catch (
                    @Suppress("SwallowedException") invalid: JacksonException,
                ) {
                    refuse(AS_TEXT)
                }
            if (!root.isArray) refuse(AS_TEXT)
            return LoadAccepted(root.values().mapIndexed { index, item -> line(index, item) })
        }

        private fun refuse(message: String): Nothing = throw LoadRefusedException(message)

        private fun line(
            index: Int,
            item: JsonNode,
        ): Line {
            if (!item.isObject || item.properties().any { !it.value.isString }) refuse(AS_TEXT)
            val values = item.properties().associate { it.key to it.value.asString() }
            val ofCheck = "check" in values && "difference" in values && OF_CHECK.containsAll(values.keys)
            val ofRow =
                "entity" in values && "legacyId" in values && OF_ROW.containsAll(values.keys) && values["code"] != ""
            val difference = values["difference"]
            if (values["reason"].isNullOrBlank() || !(ofCheck || ofRow)) {
                refuse("$WRONG; line ${index + 1} is not.")
            }
            if (ofCheck && !DECIMAL.matches(checkNotNull(difference))) refuse(AS_TEXT)
            return Line(
                values["check"],
                values["group"],
                if (ofCheck) BigDecimal(difference) else null,
                values["entity"],
                values["legacyId"],
                values["code"],
                checkNotNull(values["reason"]),
            )
        }
    }
}
