package com.eolentislabs.eolent.load

import java.nio.file.Path

/** What a command says in words: counts, and a few rows of each kind. All of them are in the JSON. */
internal object LoadSaid {
    private const val ROWS_NAMED = 3

    fun of(plan: LoadPlanReport): String {
        val lines = mutableListOf("Read, nothing written:")
        plan.entries.forEach {
            lines +=
                "  ${it.entity} from ${it.table}: ${it.read} rows, ${it.rejected} would be rejected, ${it.merged} merged, " +
                "${it.leftOut} left out"
        }

        fun section(
            title: String,
            content: List<String>,
        ) {
            if (content.isNotEmpty()) {
                lines += "$title:"
                lines += content
            }
        }
        section(
            "Would be rejected",
            grouped(plan.rejected.map { "${it.entity} ${it.field.orEmpty()} ${it.code}" to (it.legacyId ?: "a row without a key") }),
        )
        section("Would be marked", plan.marked.map { "  ${it.entity} ${it.field} ${it.code}: ${it.count}" })
        section("To look at", grouped(plan.listed.map { "${it.entity} ${it.code}" to it.legacyId }))
        section(
            "Groups with rows that are not confirmed, which are not merged",
            plan.unconfirmedGroups.map { "  ${it.entity} ${it.group}: ${it.confirmed} confirmed, ${it.unconfirmed} not" },
        )
        section(
            "Entities without \"import\": creating their records may call an outside service",
            plan.noImport.map { "  $it" },
        )
        section("A run would be refused", plan.problems.map { "  $it" })
        if (plan.sourceUserCanWrite) lines += "The user of the old database can write it: give the load a user that only reads."
        if (plan.noChecks) lines += "The mapping declares no checks of its own."
        lines +=
            "Unique values, references the database enforces and the rules of the modules show only in a run: rehearse " +
            "into a database that is thrown away."
        return lines.joinToString("\n")
    }

    private fun grouped(rows: List<Pair<String, String>>): List<String> =
        rows.groupBy({ it.first }, { it.second }).map { (what, found) ->
            "  $what: ${found.size} (${found.take(ROWS_NAMED).joinToString()}${if (found.size > ROWS_NAMED) ", ..." else ""})"
        }

    fun of(result: LoadResult): String {
        val lines =
            result.entries
                .map {
                    "${it.entity} from ${it.table}: ${it.read} read, ${it.created} created, ${it.updated} updated, " +
                        "${it.unchanged} unchanged, ${it.kept} kept, ${it.merged} merged, ${it.rejected} rejected, " +
                        "${it.leftOut} left out, ${it.deleted} deleted here, ${it.erased} erased"
                }.toMutableList()
        result.entries.filter { it.goneAbsent + it.goneLeftOut > 0 }.forEach {
            lines +=
                "${it.entity} from ${it.table}, old records gone: ${it.goneAbsent} whose old row is no longer there, " +
                "${it.goneLeftOut} whose old row is left out"
        }
        result.unconfirmedGroups.forEach {
            lines +=
                "Not merged, not every row is confirmed: ${it.entity} ${it.group} " +
                "(${it.unconfirmed} of ${it.confirmed + it.unconfirmed})"
        }
        lines +=
            "Rejected rows: ${result.rejected.size}; marked: ${result.marked.size}; listed: ${result.listed.size}. " +
            "Run check for the report."
        return lines.joinToString("\n")
    }

    fun of(
        report: LoadReport,
        noChecks: Boolean,
        file: Path?,
    ): String {
        val lines =
            mutableListOf(
                if (report.verdict == "passed") {
                    "PASSED: the old and the new data agree."
                } else {
                    "NOT PASSED: the old and the new data do not agree yet."
                },
                report.holdsIf,
            )
        report.sums.filter { !it.accepted && it.difference != "0" }.forEach {
            val group = it.group?.let { name -> " $name" }.orEmpty()
            val merged = if (it.merged == "0") "" else " (${it.merged} of it from merged rows)"
            lines += "  ${it.check}$group: old ${it.source}, new ${it.target}, difference ${it.difference}$merged"
        }
        lines +=
            "  rejected rows not accepted: ${report.rejected.count { !it.accepted }}; " +
            "conflicts not accepted: ${report.conflicts.count { !it.accepted }}"
        if (noChecks) lines += "The mapping declares no checks of its own: no count and no sum was compared by it."
        if (file != null) lines += "The report, which holds personal data: $file"
        return lines.joinToString("\n")
    }
}
