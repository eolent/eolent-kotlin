package com.eolentislabs.eolent.cli.mcp

import io.modelcontextprotocol.spec.McpSchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode

/** The read tools: the application's modules, manifests and operations, its module guides and the documents. */
internal class ReadTools(
    private val files: AppFiles,
    index: () -> DocIndex,
) {
    // Only search_docs and read_doc need the index, which reads every document.
    private val docs by lazy(index)

    fun call(
        name: String,
        arguments: Map<String, Any?>,
    ): McpSchema.CallToolResult =
        when (name) {
            "list_modules" -> listModules()
            "get_manifest" -> getManifest(Arguments.text(arguments, "module"))
            "list_operations" -> listOperations(arguments)
            "get_module_guide" -> getModuleGuide(Arguments.text(arguments, "module"))
            "search_docs" -> searchDocs(arguments)
            "read_doc" -> readDoc(Arguments.text(arguments, "path"), Arguments.text(arguments, "heading"))
            else -> Results.failed("no tool \"$name\"")
        }

    private fun listModules(): McpSchema.CallToolResult {
        val answer = nodes.objectNode()
        answer.put("appRoot", files.appRoot?.fileName?.toString())
        val modules = answer.putArray("modules")
        files.modules().forEach { module ->
            val manifest = module.manifest
            val row =
                modules
                    .addObject()
                    .put("module", module.module)
                    .put("name", module.key)
                    .put("hasManifest", manifest != null)
            row.set("version", manifest?.get("version"))
            row.set("displayName", manifest?.get("displayName"))
            val entities = row.putArray("entities")
            manifest?.get("entities")?.forEach { entity -> entity["name"]?.let(entities::add) }
            row.set("dependencies", manifest?.get("dependencies"))
        }
        return Results.ok(answer)
    }

    private fun getManifest(module: String?): McpSchema.CallToolResult {
        val found = module?.let(files::find) ?: return Results.failed("no module \"$module\"; list_modules names them")
        return found.manifest?.let { Results.ok(it.deepCopy()) } ?: Results.failed("the module \"$module\" has no readable module.json")
    }

    private fun listOperations(arguments: Map<String, Any?>): McpSchema.CallToolResult {
        val module = Arguments.text(arguments, "module")
        val entity = Arguments.text(arguments, "entity")
        val permission = Arguments.text(arguments, "permission")
        val answer = nodes.objectNode()
        val rows = answer.putArray("operations")
        val modules =
            files.modules().filter {
                module == null || it.module.equals(module, ignoreCase = true) || it.key.equals(module, ignoreCase = true)
            }
        for (found in modules) {
            found.manifest?.get("operations")?.filterIsInstance<ObjectNode>()?.forEach { operation ->
                val matches =
                    (entity == null || AppFiles.text(operation["entity"]).equals(entity, ignoreCase = true)) &&
                        (permission == null || AppFiles.text(operation["permission"]) == permission)
                if (matches) rows.add(operation.deepCopy().put("module", found.key))
            }
        }
        return Results.ok(answer)
    }

    private fun getModuleGuide(module: String?): McpSchema.CallToolResult {
        val found = module?.let(files::find) ?: return Results.failed("no module \"$module\"; list_modules names them")
        val answer = nodes.objectNode()
        for (name in listOf("AGENTS.md", "llms.txt")) answer.put(name, files.readText(found.folder.resolve(name)))
        // The reference part of the guide, kept apart so the guide leaves its room to the module's own rules (a module made
        // before it has none).
        files.readText(found.folder.resolve(REFERENCE))?.let { answer.put(REFERENCE, it) }
        return Results.ok(answer)
    }

    private fun searchDocs(arguments: Map<String, Any?>): McpSchema.CallToolResult {
        val query = Arguments.text(arguments, "query") ?: return Results.failed("give the words to look for (query)")
        val limit = (Arguments.number(arguments, "limit") ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return Results.ok(docs.search(query, limit))
    }

    private fun readDoc(
        path: String?,
        heading: String?,
    ): McpSchema.CallToolResult {
        val text = path?.let { docs.read(it, heading) } ?: return Results.failed("no document \"$path\"; search_docs names them")
        val answer =
            nodes
                .objectNode()
                .put("path", path)
                .put("heading", heading)
                .put("text", text)
        return Results.ok(answer)
    }

    private companion object {
        val nodes: JsonNodeFactory = JsonNodeFactory.instance
        const val DEFAULT_LIMIT = 5
        const val REFERENCE = "docs/agents/module-guide.md"
        const val MAX_LIMIT = 20
    }
}

/** The arguments of a call, read leniently: the SDK's types carry no nullness, and a client may leave out anything optional. */
internal object Arguments {
    fun text(
        arguments: Map<String, Any?>,
        name: String,
    ): String? = arguments[name] as? String

    fun flag(
        arguments: Map<String, Any?>,
        name: String,
    ): Boolean = arguments[name] == true

    fun number(
        arguments: Map<String, Any?>,
        name: String,
    ): Int? = (arguments[name] as? Number)?.toInt()
}

/** Tool results: the JSON as text (for every client) and as structured content. */
internal object Results {
    private val mapper = AppFiles.mapper

    fun ok(result: JsonNode): McpSchema.CallToolResult = of(result, error = false)

    fun of(
        result: JsonNode,
        error: Boolean,
    ): McpSchema.CallToolResult {
        val builder =
            McpSchema.CallToolResult
                .builder()
                .addTextContent(mapper.writeValueAsString(result))
                .isError(error)
        if (result is ObjectNode) builder.structuredContent(mapper.convertValue(result, Map::class.java))
        return builder.build()
    }

    /** [result] with one more text after its own. */
    fun adding(
        result: McpSchema.CallToolResult,
        text: String,
    ): McpSchema.CallToolResult {
        val builder = McpSchema.CallToolResult.builder().isError(result.isError)
        result.content().forEach { builder.addContent(it) }
        builder.addTextContent(text)
        result.structuredContent()?.let { builder.structuredContent(it) }
        return builder.build()
    }

    fun failed(message: String): McpSchema.CallToolResult =
        McpSchema.CallToolResult
            .builder()
            .addTextContent(message)
            .isError(true)
            .build()
}
