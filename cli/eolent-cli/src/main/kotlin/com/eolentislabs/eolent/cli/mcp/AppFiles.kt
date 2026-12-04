package com.eolentislabs.eolent.cli.mcp

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path

/** One module of the application as the read tools see it: its folder name, package, manifest name and manifest. */
internal data class ModuleInfo(
    val folder: Path,
    val module: String,
    val manifest: ObjectNode?,
) {
    /** The manifest's `name` (the key other modules use), or the folder's name. */
    val key: String get() = manifest?.get("name")?.takeIf { it.isString }?.asString() ?: module
}

/**
 * What the read tools may look at: the modules and manifests of the Kotlin application the server was started in (the
 * nearest folder at or above the root with an eolent.json of stack kotlin). Nothing is read through a link.
 */
internal class AppFiles(
    root: Path,
) {
    /** The folder the server was started in (or `--root`). */
    val root: Path = root.toAbsolutePath().normalize()

    /** The application's folder, or null when there is none at or above [root]. */
    val appRoot: Path?
        get() =
            generateSequence(root) { it.parent }.firstOrNull { folder ->
                val marker = folder.resolve("eolent.json")
                Files.isRegularFile(marker) &&
                    runCatching { mapper.readTree(Files.readString(marker))["stack"]?.asString() == "kotlin" }.getOrDefault(false)
            }

    /** The modules under `modules/`: a folder with a `<name>-api` project. */
    fun modules(): List<ModuleInfo> {
        val app = appRoot ?: return emptyList()
        val folder = app.resolve("modules")
        if (!Files.isDirectory(folder) || Files.isSymbolicLink(folder)) return emptyList()
        return Files.list(folder).use { stream ->
            stream
                .toList()
                .filter { Files.isDirectory(it) && !Files.isSymbolicLink(it) }
                .filter { Files.isDirectory(it.resolve("${it.fileName}-api")) }
                .sortedBy { it.fileName.toString() }
                .map { ModuleInfo(it, it.fileName.toString(), manifest(app, it)) }
        }
    }

    /** The module with this name: its folder (`time-tracking`), its manifest name, or the PascalCase name (`TimeTracking`). */
    fun find(module: String): ModuleInfo? {
        val kebab = module.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").lowercase()
        return modules().firstOrNull {
            it.module.equals(module, ignoreCase = true) || it.key.equals(module, ignoreCase = true) || it.module == kebab
        }
    }

    /** The text of a file under the application, or null when it does not exist or is, or lies behind, a link. */
    fun readText(path: Path): String? = appRoot?.let { Confinement.readText(it, path) }

    private fun manifest(
        app: Path,
        folder: Path,
    ): ObjectNode? {
        val name = folder.fileName.toString()
        val path = folder.resolve("$name-api/src/main/resources/META-INF/eolent/modules/$name/module.json")
        val text = Confinement.readText(app, path) ?: return null
        return runCatching { mapper.readTree(text) as? ObjectNode }.getOrNull()
    }

    companion object {
        val mapper: JsonMapper = JsonMapper.builder().build()

        fun text(node: JsonNode?): String? = node?.takeIf { it.isString }?.asString()
    }
}
