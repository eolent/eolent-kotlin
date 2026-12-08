package com.eolentislabs.eolent.cli.mcp

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ToolRunner
import com.eolentislabs.eolent.cli.WebTool
import io.modelcontextprotocol.spec.McpSchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path

/**
 * The write tools: each runs a command of this command line in this process, in the application's folder (the server's
 * root for new_application), and answers its JSON report with the secrets taken out. A report's command lines also name
 * the tool that does the same.
 */
internal class WriteTools(
    private val files: AppFiles,
    private val runner: ToolRunner,
    private val allowDatabase: Boolean = false,
) {
    fun call(
        name: String,
        arguments: Map<String, Any?>,
    ): McpSchema.CallToolResult {
        val dryRun = Arguments.flag(arguments, "dryRun")
        val (words, problem) = words(name, arguments)
        if (problem != null) return Results.failed(problem)
        // A web project behind a proxy needs an @eolent/web that has the variant: refused before the application is made.
        if (name == "new_application" && Arguments.flag(arguments, "web") && Arguments.text(arguments, "auth") == "proxy") {
            WebTool(runner).proxyProblem()?.let { return Results.failed(it) }
        }
        val folder = if (name == "new_application") files.root else files.appRoot ?: files.root
        val result = run(words!!, dryRun, folder)
        // new_application with web: the web project goes into the new application once it exists.
        if (name == "new_application" && Arguments.flag(arguments, "web") && !result.isError) {
            val app = if (Arguments.flag(arguments, "here")) files.root else files.root.resolve(Arguments.text(arguments, "name")!!)
            val auth = Arguments.text(arguments, "auth") ?: "oidc"
            // A dry run made no application folder for web add to run in: the plan names the step instead.
            if (dryRun) return Results.of(combine(result, plannedWeb(auth)), error = false)
            return run(listOf("web", "add", "--auth", auth), dryRun, app, before = result)
        }
        return result
    }

    private fun words(
        name: String,
        arguments: Map<String, Any?>,
    ): Pair<List<String>?, String?> {
        val text = { key: String -> Arguments.text(arguments, key) }
        Inputs.problem(name, arguments)?.let { return null to it }
        val words =
            when (name) {
                "new_application" -> {
                    listOf("new", text("name")!!) + Inputs.flag(arguments, "here")
                }

                "add_module" -> {
                    listOf("module", "add", text("name")!!, "--entity", text("entity")!!) + Inputs.entityWords(arguments, false)
                }

                "add_entity" -> {
                    listOf("entity", "add", text("entity")!!, "--module", text("module")!!) +
                        Inputs.entityWords(arguments, true)
                }

                "add_web_project" -> {
                    listOf("web", "add")
                }

                "sync_web_client" -> {
                    listOf("web", "sync")
                }

                "add_migration" -> {
                    listOf("migrations", "add", text("name")!!)
                }

                "apply_migrations" -> {
                    listOf("migrations", "apply")
                }

                else -> {
                    return null to "no tool \"$name\""
                }
            }
        return words to null
    }

    private fun run(
        words: List<String>,
        dryRun: Boolean,
        folder: Path,
        before: McpSchema.CallToolResult? = null,
    ): McpSchema.CallToolResult {
        val out = ByteArrayOutputStream()
        val all = words + "--json" + (if (dryRun) listOf("--dry-run") else emptyList())
        val code = CliApp(PrintStream(out, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream()), runner).run(all, folder)
        val text = Redactor.redact(out.toString(Charsets.UTF_8))
        val report =
            runCatching { AppFiles.mapper.readTree(text) }.getOrNull()
                ?: return Results.failed("the command did not answer with a report: ${text.trim()}")
        nameTools(report, allowDatabase)
        val combined = before?.let { combine(it, report) } ?: report
        return Results.of(combined, error = code != 0)
    }

    private fun plannedWeb(auth: String): JsonNode =
        AppFiles.mapper.createObjectNode().also {
            it.put("dryRun", true)
            it.put("planned", withTools("eolent web add --auth $auth", allowDatabase) + ", once the application exists")
        }

    // new_application with web answers both reports, the application's first.
    private fun combine(
        first: McpSchema.CallToolResult,
        second: JsonNode,
    ): JsonNode {
        val earlier = AppFiles.mapper.readTree((first.content().first() as McpSchema.TextContent).text())
        return AppFiles.mapper.createObjectNode().also {
            it.set("application", earlier)
            it.set("web", second)
        }
    }

    companion object {
        /** The command lines a report names (in its error or what comes next), and the tool that does the same. */
        private val toolOfCommand =
            listOf(
                "eolent module add" to "add_module",
                "eolent entity add" to "add_entity",
                "eolent migrations add" to "add_migration",
                "eolent migrations apply" to "apply_migrations",
                "eolent web add" to "add_web_project",
                "eolent web sync" to "sync_web_client",
                "eolent new" to "new_application",
            )

        /**
         * [text] with the tools of the commands it names: a client of this server calls tools, not a command line. Without
         * [allowDatabase] apply_migrations is not offered, so the text says to ask the person to run the command instead.
         */
        fun withTools(
            text: String,
            allowDatabase: Boolean,
        ): String {
            val named = toolOfCommand.filter { (command, _) -> contains(text, command) }.map { it.second }.distinct()
            val tools = if (allowDatabase) named else named - "apply_migrations"
            val withheld = !allowDatabase && "apply_migrations" in named
            return text +
                (if (tools.isEmpty()) "" else " [tool: ${tools.joinToString()}]") +
                (if (withheld) " [ask the person to run it: this server applies no migrations without --allow-database]" else "")
        }

        // "eolent new" must not match "eolent newer": the command ends at the end or before a character that is no letter.
        private fun contains(
            text: String,
            command: String,
        ): Boolean = Regex(Regex.escape(command) + "(?![\\p{L}\\p{Nd}])").containsMatchIn(text)

        private fun nameTools(
            report: JsonNode,
            allowDatabase: Boolean,
        ) {
            if (report !is ObjectNode) return
            report["error"]?.takeIf { it.isString }?.let { report.put("error", withTools(it.asString(), allowDatabase)) }
            (report["next"] as? ArrayNode)?.let { next ->
                for (i in 0 until next.size()) {
                    next[i].takeIf { it.isString }?.let { next.set(i, withTools(it.asString(), allowDatabase)) }
                }
            }
        }
    }
}

/** The inputs of the write tools that the command line cannot check itself, and their translation into its words. */
internal object Inputs {
    private val providers = setOf("postgresql", "mysql")

    // The boolean inputs of the write tools: a value that is not true, false or null (the text "true", 1) is refused, so
    // a mistyped dryRun never falls back to a real run.
    private val flags = listOf("dryRun", "web", "here", "ui", "delete", "noCreate", "noUpdate")

    fun flag(
        arguments: Map<String, Any?>,
        name: String,
    ): List<String> = if (Arguments.flag(arguments, name)) listOf("--${name.replace(Regex("([A-Z])"), "-$1").lowercase()}") else emptyList()

    /** The problem with [arguments] of the tool [name] that only this server sees, or null. */
    fun problem(
        name: String,
        arguments: Map<String, Any?>,
    ): String? {
        val version = Arguments.text(arguments, "eolentVersion")
        val provider = Arguments.text(arguments, "provider")
        val required = requiredOf(name).firstOrNull { Arguments.text(arguments, it).isNullOrEmpty() }
        val notBoolean = flags.firstOrNull { arguments[it] != null && arguments[it] !is Boolean }
        return when {
            notBoolean != null -> {
                "$notBoolean is true or false (a JSON boolean), not ${arguments[notBoolean]}"
            }

            required != null -> {
                "give $required"
            }

            version != null && version != CliApp.cliVersion -> {
                "this server makes applications on Eolent ${CliApp.cliVersion}; for $version, use the command line of that version"
            }

            Arguments.text(arguments, "prefix") != null -> {
                "prefix is not used on Kotlin: a module's package comes from the application's"
            }

            provider != null && provider !in providers -> {
                "provider is postgresql or mysql on Kotlin (both get the migration anyway)"
            }

            Arguments.text(arguments, "auth")?.let { it != "oidc" && it != "own" && it != "proxy" } == true -> {
                "auth is oidc, own or proxy"
            }

            else -> {
                fieldProblem(arguments["fields"])
            }
        }
    }

    /**
     * The command line words of an entity's options: plural, fields and ui, and with [operations] (add_entity's schema
     * declares them, add_module's does not) delete and the operations.
     */
    fun entityWords(
        arguments: Map<String, Any?>,
        operations: Boolean,
    ): List<String> {
        val words = mutableListOf<String>()
        Arguments.text(arguments, "plural")?.let { words += listOf("--plural", it) }
        fields(arguments["fields"]).forEach { words += listOf("--field", it) }
        words += flag(arguments, "ui")
        if (!operations) return words
        for (name in listOf("delete", "noCreate", "noUpdate")) words += flag(arguments, name)
        Arguments.text(arguments, "deletePermission")?.let { words += listOf("--delete-permission", it) }
        return words
    }

    private fun requiredOf(name: String): List<String> =
        when (name) {
            "new_application", "add_migration" -> listOf("name")
            "add_module" -> listOf("name", "entity")
            "add_entity" -> listOf("entity", "module")
            else -> emptyList()
        }

    // A field's name, type and reference become parts of the command line's name:type:option text, so none may hold the
    // separator: Project:12 would add an option the caller did not set as one. The command line checks everything else.
    private fun fieldProblem(fields: Any?): String? {
        if (fields == null) return null
        val list = fields as? List<*> ?: return "fields is a list of fields"
        for (field in list) {
            val map = field as? Map<*, *> ?: return "every field needs a name and a type"
            val name = map["name"] as? String
            val type = map["type"] as? String
            if (name.isNullOrEmpty() || type.isNullOrEmpty()) return "every field needs a name and a type"
            optionProblem(name, map)?.let { return it }
            if (listOf(name, type, map["reference"] as? String).any { it?.contains(':') == true }) {
                return "the field \"$name\" has a ':' in its name, type or reference; each is one " +
                    "word (options are properties of the field)"
            }
        }
        return null
    }

    // A field option of the wrong JSON type ("required": "true", "length": "120") is refused, not dropped.
    private fun optionProblem(
        name: String,
        field: Map<*, *>,
    ): String? {
        val notWhole =
            listOf("length", "precision", "scale").firstOrNull { option ->
                field[option].let { it != null && (it !is Number || it.toDouble() % 1 != 0.0) }
            }
        return when {
            field["required"].let { it != null && it !is Boolean } -> "the field \"$name\": required is true or false"
            notWhole != null -> "the field \"$name\": $notWhole is a whole number"
            field["reference"].let { it != null && it !is String } -> "the field \"$name\": reference is an entity name"
            else -> null
        }
    }

    private fun fields(fields: Any?): List<String> =
        (fields as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { field ->
            buildString {
                append(field["name"]).append(':').append(field["type"])
                if (field["required"] == true) append(":required")
                (field["length"] as? Number)?.let { append(':').append(it.toInt()) }
                val precision = field["precision"] as? Number
                val scale = field["scale"] as? Number
                if (precision != null || scale != null) {
                    append(
                        ":precision=",
                    ).append(precision?.toInt() ?: DEFAULT_PRECISION).append(',').append(scale?.toInt() ?: DEFAULT_SCALE)
                }
                (field["reference"] as? String)?.let { append(":ref=").append(it) }
            }
        }

    private const val DEFAULT_PRECISION = 18
    private const val DEFAULT_SCALE = 4
}
