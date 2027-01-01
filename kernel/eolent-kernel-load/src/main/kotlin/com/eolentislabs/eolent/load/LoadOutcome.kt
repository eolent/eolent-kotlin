package com.eolentislabs.eolent.load

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

// What a run leaves for the check and the close, which are commands of their own: counts and the like, no value and no
// identifier of an old record.
internal class LoadOutcome(
    val mapping: String,
    val readAt: Instant,
    val sourceUserCanWrite: Boolean,
    val counts: List<LoadReportCounts>,
    val changedValues: List<LoadChangedValue>,
    val series: Map<String, Long>,
) {
    fun toJson(): String =
        MAPPER.writeValueAsString(
            mapOf(
                "mapping" to mapping,
                "readAt" to readAt.toString(),
                "sourceUserCanWrite" to sourceUserCanWrite,
                "counts" to counts,
                "changedValues" to changedValues,
                "series" to series,
            ),
        )

    companion object {
        private val MAPPER: JsonMapper = JsonMapper()

        fun parse(json: String): LoadOutcome {
            val root = MAPPER.readTree(json)
            return LoadOutcome(
                root.get("mapping").asString(),
                Instant.parse(root.get("readAt").asString()),
                root.get("sourceUserCanWrite").booleanValue(),
                root.get("counts").values().map(::counts),
                root.get("changedValues").values().map {
                    LoadChangedValue(
                        it.get("entity").asString(),
                        it.get("field").asString(),
                        it.get("rule").asString(),
                        it.get("count").intValue(),
                        it.get("difference").decimalValue(),
                    )
                },
                root.get("series").properties().associate { it.key to it.value.longValue() },
            )
        }

        private fun counts(node: JsonNode): LoadReportCounts {
            fun number(name: String) = node.get(name).intValue()
            return LoadReportCounts(
                node.get("entity").asString(),
                node.get("table").asString(),
                number("read"),
                number("created"),
                number("updated"),
                number("unchanged"),
                number("kept"),
                number("merged"),
                number("rejected"),
                number("leftOut"),
                number("deleted"),
                number("erased"),
                number("goneAbsent"),
                number("goneLeftOut"),
            )
        }
    }
}
