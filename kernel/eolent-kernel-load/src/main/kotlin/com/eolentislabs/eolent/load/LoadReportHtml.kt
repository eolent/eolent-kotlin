package com.eolentislabs.eolent.load

import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// The report as a page that prints: the verdict first, then tables in the words of the people who own the data. It runs
// nothing and loads nothing.
internal object LoadReportHtml {
    private val WORDS =
        mapOf(
            "Eolent.Validation.Required" to "a value that is needed is missing",
            "Eolent.Validation.Invalid" to "a value is not of the right kind",
            "Eolent.Validation.TooLong" to "a text is too long",
            "Eolent.Validation.TooShort" to "a text is too short",
            "Eolent.Validation.OutOfRange" to "a number is out of range",
            "Eolent.Validation.Duplicate" to "the same value or row exists already",
            "Eolent.Validation.UnknownValue" to "it refers to something that is not there",
            "Eolent.Load.ReferenceErased" to "it refers to a record that was erased here",
            "defaulted" to "a value was missing and a default was put in",
            "no-owner" to "nobody owns the record",
            "unresolved" to "it refers to something that is not there, so the field is empty",
            "kept" to "it was changed in the new application, which keeps its version",
            "gone" to "the old row is no longer there, or the entry now leaves it out; the record was kept",
            "deleted" to "the record was deleted in the new application and stays so",
            "erased" to "the record was erased and is not loaded again",
            "not-updatable" to "the old row changed, but this record cannot be changed by a load",
            "merge-difference" to "rows that were merged had different values; the survivor's were kept",
            "merge-refused" to "the rows were loaded apart earlier, so they were not merged",
            "unmatched-user" to "an old user has no user here",
            "inexact-time" to "a time did not exist or existed twice in the time zone",
            "outside-series" to "a number does not have the shape of its series",
            "value-differs" to "a value of the record is not the one of the old row",
            "unused-acceptance" to "an accepted difference that no longer matches anything",
            "trimmed" to "spaces at the ends removed",
            "blank" to "a text of spaces became empty",
            "rounded" to "rounded",
        )
    private val READ_AT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    private const val STYLE =
        "body{font-family:sans-serif;margin:2em}table{border-collapse:collapse;margin:0 0 1.5em}" +
            "th,td{border:1px solid #999;padding:.2em .5em;text-align:left;vertical-align:top}" +
            ".failed{color:#a00}.passed{color:#060}tr{page-break-inside:avoid}.sign{margin-top:4em}"

    fun write(report: LoadReport): String {
        val page = StringBuilder()
        page
            .append("<!DOCTYPE html>\n<html lang=\"en\"><head><meta charset=\"utf-8\">")
            .append("<meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'; style-src 'unsafe-inline'\">")
            .append("<title>Load report</title><style>")
            .append(STYLE)
            .append("</style></head><body>\n")
        val headline =
            when {
                report.verdict != "passed" -> "NOT PASSED: the old and the new data do not agree yet"
                report.notCompared.isEmpty() -> "PASSED: the old and the new data agree"
                else -> "PASSED: what was compared agrees"
            }
        page.append("<h1 class=\"${report.verdict}\">$headline</h1>\n")
        report.notCompared.forEach { page.append("<p><strong>${encode(LoadSaid.notCompared(it))}</strong></p>\n") }
        page.append("<p><strong>${report.holdsIf}</strong></p>\n")
        page.append("<p><strong>This report holds personal data.</strong> Keep it where only those who need it can read it.</p>\n")
        compared(page, report)
        outcome(page, report)
        page.append("<p class=\"sign\">Name: ______________________________ &nbsp; Date: ______________</p>\n</body></html>\n")
        return page.toString()
    }

    private fun compared(
        page: StringBuilder,
        report: LoadReport,
    ) {
        val reader = if (report.sourceUserCanWrite) "yes: give the load a user that only reads" else "no"
        table(
            page,
            "What was compared",
            listOf("", ""),
            listOf(
                listOf("Old system", report.source.name),
                listOf("Read at", READ_AT.format(report.source.readAt)),
                listOf("Tenant", report.tenantId.toString()),
                listOf("Application version", report.applicationVersion),
                listOf("Mapping", report.mappingFingerprint),
                listOf("The reader of the old database can also change it", reader),
            ),
        )
        table(
            page,
            "Rows",
            listOf("Records", "Old table", "Read", "New", "Updated", "Unchanged", "Kept", "Merged", "Not loaded", "Left out") +
                listOf("Deleted here", "Erased", "Old row not there", "Old row left out"),
            report.counts.map { c ->
                listOf(c.entity, c.table) +
                    listOf(c.read, c.created, c.updated, c.unchanged, c.kept, c.merged, c.rejected, c.leftOut, c.deleted)
                        .plus(listOf(c.erased, c.goneAbsent, c.goneLeftOut))
                        .map(Int::toString)
            },
        )
        table(
            page,
            "Totals, old against new",
            listOf("Check", "Group", "Old", "New", "Difference", "Of it from merged rows", "Judged"),
            report.sums.map { s ->
                val judged =
                    when {
                        s.difference == "0" -> "agrees"
                        s.accepted -> "accepted: ${s.reason}"
                        else -> "DOES NOT AGREE"
                    }
                listOf(s.check, s.group.orEmpty(), s.source, s.target, s.difference, s.merged, judged)
            },
        )
    }

    private fun outcome(
        page: StringBuilder,
        report: LoadReport,
    ) {
        fun judged(
            accepted: Boolean,
            reason: String?,
        ) = if (accepted) "accepted: $reason" else "NOT ACCEPTED"
        table(
            page,
            "Rows that were not loaded",
            listOf("Records", "Old row", "Field", "Why", "Judged"),
            report.rejected.map { listOf(it.entity, it.legacyId, it.field.orEmpty(), say(it.code), judged(it.accepted, it.reason)) },
        )
        table(
            page,
            "Changed both here and in the old system",
            listOf("Records", "Old row", "Judged"),
            report.conflicts.map { listOf(it.entity, it.legacyId, judged(it.accepted, it.reason)) },
        )
        table(
            page,
            "Loaded, to be looked at",
            listOf("Records", "Old row", "Field", "Why"),
            report.marked.map { listOf(it.entity, it.legacyId, it.field, say(it.code)) },
        )
        table(page, "Merged", listOf("Records", "Old row", "Now part of"), report.merged.map { listOf(it.entity, it.legacyId, it.into) })
        table(
            page,
            "Also noted",
            listOf("Records", "Old row", "What"),
            report.listed.map { listOf(it.entity, it.legacyId, listOfNotNull(it.field, say(it.code)).joinToString(": ")) },
        )
        table(
            page,
            "Values that were changed on the way",
            listOf("Records", "Field", "How", "How many", "Difference"),
            report.changedValues.map {
                val difference = if (it.rule == "rounded") it.difference.toPlainString() else ""
                listOf(it.entity, it.field, say(it.rule), it.count.toString(), difference)
            },
        )
        table(
            page,
            "Records that no load made (not counted above)",
            listOf("Records", "How many"),
            report.unloaded.map { listOf(it.entity, it.count.toString()) },
        )
        table(
            page,
            "Records side by side",
            listOf("Records", "Old row", "Old", "New"),
            report.samples.map { listOf(it.entity, it.legacyId, values(it.old), values(it.new)) },
        )
    }

    private fun say(code: String): String = WORDS[code] ?: "the application's rule $code"

    private fun values(values: Map<String, String?>): String = values.entries.joinToString("; ") { "${it.key}: ${it.value.orEmpty()}" }

    private fun encode(text: String): String =
        text
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&#39;")

    private fun table(
        page: StringBuilder,
        title: String,
        headers: List<String>,
        rows: List<List<String>>,
    ) {
        page.append("<h2>").append(encode(title)).append("</h2>\n")
        if (rows.isEmpty()) {
            page.append("<p>None.</p>\n")
            return
        }
        page.append("<table><tr>")
        headers.forEach { page.append("<th>").append(encode(it)).append("</th>") }
        page.append("</tr>\n")
        for (row in rows) {
            page.append("<tr>")
            row.forEach { page.append("<td>").append(encode(it)).append("</td>") }
            page.append("</tr>\n")
        }
        page.append("</table>\n")
    }
}
