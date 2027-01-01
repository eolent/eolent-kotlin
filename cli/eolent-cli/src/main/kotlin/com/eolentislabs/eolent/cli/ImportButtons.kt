package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path

/** The first @eolent/web with `import`, which puts Import from Excel into written screens. */
internal const val FIRST_IMPORT_SCREENS_WEB: String = "0.2.0-alpha.21"

/** What the adding of import buttons did: the steps of the report, the words for what comes next, whether eolent-web ran. */
internal data class ImportButtons(
    val steps: List<ReportStep> = emptyList(),
    val notes: List<String> = emptyList(),
    val ran: Boolean = false,
    val error: String? = null,
)

/**
 * Puts Import from Excel into the list screens written before their entity had an import (`eolent-web import`, which keeps
 * what was edited). Nothing runs for an entity without such a screen, or whose screen has the import's file already: a button
 * that a person took out of the screen stays away for as long as that file is kept.
 */
internal class ImportButtonAdder(
    private val root: Path,
    private val tool: WebTool,
    private val dryRun: Boolean,
) {
    private val mapper = JsonMapper.builder().build()

    /** The entity of one definition file, a path under the application's root. */
    fun add(
        definition: String,
        module: String,
        entity: String,
    ): ImportButtons {
        val screens = root.resolve(WebCommand.WEB).resolve("src/modules/${kebab(module)}")
        if (!Files.isRegularFile(screens.resolve("${kebab(entity)}.tsx")) ||
            Files.exists(screens.resolve("${kebab(entity)}.import.tsx"))
        ) {
            return ImportButtons()
        }
        tool.importButtonProblem()?.let { return ImportButtons(notes = listOf(missing(entity, it))) }
        if (dryRun) {
            return ImportButtons(steps = listOf(ReportStep("run", "eolent-web import (${tool.packageSpec})", "planned", "the button")))
        }
        tool.nodeProblem(root)?.let { return ImportButtons(notes = listOf(missing(entity, it))) }
        val (steps, error) = tool.run("import", listOf("--definition", definition, "--web", WebCommand.WEB), root)
        return ImportButtons(steps = steps, ran = error == null, error = error)
    }

    /** Every entity of the application whose definition says import. */
    fun addAll(): ImportButtons {
        val modules = root.resolve("modules")
        if (!Files.isDirectory(modules)) return ImportButtons()
        val definitions =
            Files
                .list(modules)
                .use { it.toList() }
                .map { it.resolve("entities") }
                .filter(Files::isDirectory)
                .flatMap { folder -> Files.list(folder).use { it.toList() } }
                .filter { it.fileName.toString().endsWith(".json") }
                .sorted()
        return definitions.fold(ImportButtons()) { all, file ->
            val json = runCatching { mapper.readTree(Files.readString(file)) }.getOrNull()
            val module = json?.get("module")?.takeIf { it.isString }?.asString()
            val entity = json?.get("entity")?.takeIf { it.isString }?.asString()
            if (json?.get("import")?.asBoolean() != true || module == null || entity == null) {
                all
            } else {
                val one = add(root.relativize(file).toString(), module, entity)
                ImportButtons(all.steps + one.steps, all.notes + one.notes, all.ran || one.ran, all.error ?: one.error)
            }
        }
    }

    private fun missing(
        entity: String,
        why: String,
    ) = "the list of $entity has no Import from Excel button: $why; then run eolent web sync"

    private fun kebab(name: String) = EntityNames.words(name).joinToString("-")
}
