package com.eolentislabs.eolent.load

import java.nio.file.Path

/** What a command says in words: counts, and a few rows of each kind. All of them are in the JSON. */
internal object LoadSaid {
    private const val ROWS_NAMED = 3
    private const val ROWS_OF_A_VALUE = 4

    fun of(plan: LoadPlanReport): String {
        val lines = mutableListOf("Read, nothing written:")
        plan.entries.forEach {
            lines +=
                "  ${it.entity} from ${it.table}: ${it.read} rows, ${it.rejected} would be rejected" +
                (if (it.forReferred == 0) "" else " (${it.forReferred} only because a row they refer to is)") +
                ", ${it.merged} merged, " +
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
        section("Files", plan.files.map(::files))
        section("History that would be carried", plan.history.map(::history))
        section(
            "Would be rejected",
            grouped(plan.rejected.map { "${it.entity} ${it.field.orEmpty()} ${it.code}" to (it.legacyId ?: "a row without a key") }),
        )
        section(
            "Values that only one record may hold, held more than once",
            plan.repeated.groupBy { "${it.entity} ${it.fields.joinToString("+")} ${it.code}" }.map { (what, found) ->
                val named =
                    found.take(ROWS_NAMED).joinToString("; ") { repeat ->
                        repeat.legacyIds.take(ROWS_OF_A_VALUE).joinToString(" = ") +
                            (if (repeat.legacyIds.size > ROWS_OF_A_VALUE) " = ..." else "") +
                            if (repeat.alreadyThere) ", held in the application already" else ""
                    }
                "  $what: ${found.size} values ($named${if (found.size > ROWS_NAMED) "; ..." else ""})"
            },
        )
        if (plan.repeated.any { !it.alreadyThere }) lines += "A run loads only the first of the old rows that share a value."
        if (plan.repeated.any { it.alreadyThere }) {
            lines += "Where the application holds a value already, a run refuses every old row with it."
        }
        if (plan.repeated.isNotEmpty()) {
            lines +=
                "Refused rows are not loaded as they are: merge old rows that are one thing (a rule in \"merge\", then " +
                "`duplicates`, then confirm the groups), or map the field so that the values differ."
        }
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
            "The rules of the modules, references the database enforces and unique values that neither the database nor a " +
            "writer declares show only in a run: rehearse into a database that is thrown away."
        return lines.joinToString("\n")
    }

    private fun files(part: LoadPlanFiles): String =
        "  ${part.entity} from ${part.from}: ${part.read} files, ${part.missing} missing, ${part.outside} outside the folder"

    private fun history(part: LoadPlanHistory): String =
        "  ${part.entity} from ${part.from}: ${part.read} rows, ${part.rejected} would be rejected, ${part.expired} too old; " +
            "with values: ${part.values.joinToString().ifEmpty { "none" }}; " +
            "only that they changed: ${part.redacted.joinToString().ifEmpty { "none" }}"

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
        result.history.forEach {
            lines +=
                "History of ${it.entity} from ${it.from}: ${it.read} read, ${it.written} written, ${it.unchanged} unchanged, " +
                "${it.notLoaded} of rows not loaded, ${it.deleted} deleted here, ${it.erased} erased, ${it.expired} expired, " +
                "${it.rejected} rejected"
        }
        result.files.forEach {
            lines +=
                "Files of ${it.entity} from ${it.from}: ${it.read} read, ${it.added} added, ${it.unchanged} unchanged, " +
                "${it.noFile} without a path, ${it.notLoaded} of rows not loaded, ${it.deleted} deleted here, " +
                "${it.erased} erased, ${it.missing} missing, ${it.refused} refused, ${it.rejected} rejected"
        }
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

    /** What a person is told of an entity that no check names. */
    fun notCompared(entity: LoadReportNotCompared): String {
        val summed = if (entity.summed.isEmpty()) "" else ", the sums of ${entity.summed.joinToString()}"
        val values =
            if (entity.values.isEmpty()) {
                ""
            } else {
                ", and record by record the values of ${entity.values.joinToString()} where the old row has one"
            }
        val not = if (entity.uncompared.isEmpty()) "." else ". Not compared: ${entity.uncompared.joinToString()}."
        return "No check compares ${entity.entity}: that its old rows have records was compared$summed$values$not"
    }

    fun of(
        report: LoadReport,
        noChecks: Boolean,
        file: Path?,
    ): String {
        val lines =
            mutableListOf(
                when {
                    report.verdict != "passed" -> "NOT PASSED: the old and the new data do not agree yet."
                    report.notCompared.isEmpty() -> "PASSED: the old and the new data agree."
                    else -> "PASSED: what was compared agrees."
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
        if (noChecks) lines += "The mapping declares no checks of its own."
        lines += report.notCompared.map(::notCompared)
        if (report.notCompared.isNotEmpty()) lines += "Add a check of each to \"checks\" in the mapping."
        if (file != null) lines += "The report, which holds personal data: $file"
        return lines.joinToString("\n")
    }
}
