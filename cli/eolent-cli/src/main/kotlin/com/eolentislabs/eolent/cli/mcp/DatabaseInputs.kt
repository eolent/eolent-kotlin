package com.eolentislabs.eolent.cli.mcp

import java.nio.file.Path

/** The inputs of import_database and show_adoption: the words of the command they run, and what is refused before. */
internal object DatabaseInputs {
    // The inputs of the hub's contract that this stack's command does not take; prefix is refused for every tool.
    private val NOT_HERE = listOf("external", "host", "web", "window")

    fun problem(
        tool: String,
        arguments: Map<String, Any?>,
    ): String? {
        if (tool != "import_database" && tool != "show_adoption") return null
        NOT_HERE.firstOrNull { arguments[it] != null && arguments[it] != false }?.let {
            return "$it is not of a Kotlin application: leave it out"
        }
        if (Arguments.text(arguments, "module").isNullOrEmpty()) return "module is required"
        val tables = arguments["tables"] ?: return null
        val names = (tables as? List<*>)?.map { it as? String }
        val wrong = names == null || names.any { it.isNullOrBlank() || ',' in it || it.startsWith('-') }
        return if (wrong) "every name of tables is one table of the schema" else null
    }

    /** A path of an argument stays in the folder of the application: a driver is code that the server loads. */
    fun pathProblem(
        tool: String,
        arguments: Map<String, Any?>,
        folder: Path,
    ): String? {
        if (tool != "import_database" && tool != "show_adoption") return null
        val root = folder.toAbsolutePath().normalize()
        val outside =
            listOf("describe", "driver").firstOrNull { name ->
                Arguments.text(arguments, name)?.let { !root.resolve(it).normalize().startsWith(root) } == true
            }
        return outside?.let { "$it has to lie in the folder of the application" }
    }

    fun words(
        tool: String,
        arguments: Map<String, Any?>,
    ): List<String> {
        val words = mutableListOf("db", if (tool == "import_database") "import" else "adopt")
        words += listOf("--module", Arguments.text(arguments, "module")!!)
        for (name in listOf("provider", "schema", "describe", "connection", "driver")) {
            Arguments.text(arguments, name)?.let { words += listOf("--$name", it) }
        }
        (arguments["tables"] as? List<*>)?.takeIf { it.isNotEmpty() }?.let { words += listOf("--tables", it.joinToString(",")) }
        for (name in listOf("generate", "ui", "rollback")) {
            if (Arguments.flag(arguments, name)) words += "--$name"
        }
        return words
    }
}
