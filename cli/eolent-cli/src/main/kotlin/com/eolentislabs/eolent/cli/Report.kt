package com.eolentislabs.eolent.cli

import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper

/**
 * One thing a command did, or would do with `--dry-run`: [action] is `run` (a command line), `edit` (a change to a file)
 * or `check`; [status] is `done`, `planned` (dry run), `skipped` (already so: commands are idempotent) or `failed`.
 * The same shape as the .NET command line's report, so an agent reads both stacks alike.
 */
data class ReportStep(
    val action: String,
    val target: String,
    val status: String,
    val detail: String? = null,
)

/** What a command reports: as text, or as one JSON document on stdout with `--json`. */
data class Report(
    val command: String,
    val ok: Boolean,
    val dryRun: Boolean,
    val steps: List<ReportStep>,
    val error: String?,
    val next: List<String>? = null,
) {
    fun toJson(): String = mapper.writeValueAsString(this)

    fun toText(): String =
        buildString {
            steps.forEach { step ->
                append("${step.status.padEnd(STATUS_WIDTH)} ${step.action} ${step.target}")
                step.detail?.let { append(" ($it)") }
                append('\n')
            }
            error?.let { append("error: ").append(it).append('\n') }
            next?.takeIf { it.isNotEmpty() }?.let { lines ->
                append("next:\n")
                lines.forEach { append("  ").append(it).append('\n') }
            }
        }

    private companion object {
        const val STATUS_WIDTH = 8
        val mapper: JsonMapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()
    }
}
