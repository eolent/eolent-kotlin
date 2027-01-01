package com.eolentislabs.eolent.cli.mcp

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ToolRunner
import com.eolentislabs.eolent.cli.WebTool
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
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
@Suppress("CyclomaticComplexMethod", "TooManyFunctions")
internal class WriteTools(
    private val files: AppFiles,
    private val runner: ToolRunner,
    private val allowDatabase: Boolean = false,
    // The sign-in and the Console are the person's: this server never asks anyone for a secret (its input is the protocol).
    private val hosting: HostingEnvironment = HostingEnvironment.withoutAsking(),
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
        DatabaseInputs.pathProblem(name, arguments, folder)?.let { return Results.failed(it) }
        if (name == "show_adoption") return shown(words!!, folder)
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
        (Inputs.problem(name, arguments) ?: DatabaseInputs.problem(name, arguments))?.let { return null to it }
        val words =
            when (name) {
                "new_application" -> {
                    // The mode is always passed, so what a call without tenancy makes never depends on a default here.
                    listOf("new", text("name")!!, "--tenancy", text("tenancy") ?: "single") + Inputs.flag(arguments, "here")
                }

                "add_module" -> {
                    listOf("module", "add", text("name")!!, "--entity", text("entity")!!) + Inputs.entityWords(arguments, false)
                }

                "add_entity" -> {
                    listOf("entity", "add", text("entity")!!, "--module", text("module")!!) +
                        Inputs.entityWords(arguments, true)
                }

                "add_action" -> {
                    listOf("action", "add", text("module")!!, text("entity")!!, text("verb")!!) + Inputs.actionWords(arguments)
                }

                "add_attachments" -> {
                    listOf("attachments", "add", text("module")!!, text("entity")!!)
                }

                "add_bulk" -> {
                    listOf("bulk", "add", text("module")!!, text("entity")!!)
                }

                "add_history" -> {
                    listOf("history", "add", text("module")!!, text("entity")!!)
                }

                "add_import" -> {
                    listOf("import", "add", text("module")!!, "--entity", text("entity")!!)
                }

                "soft_delete_entity" -> {
                    listOf("entity", "soft-delete", text("module")!!, text("entity")!!)
                }

                "add_job" -> {
                    listOf("job", "add", text("name")!!, "--module", text("module")!!) + Inputs.optionWords(name, arguments)
                }

                "add_client" -> {
                    listOf("client", "add", text("service")!!, "--module", text("module")!!) + Inputs.optionWords(name, arguments)
                }

                "login_status" -> {
                    listOf("login", "status")
                }

                "deploy" -> {
                    listOf("deploy") + Inputs.deployWords(arguments)
                }

                "import_database", "show_adoption" -> {
                    DatabaseInputs.words(name, arguments)
                }

                else -> {
                    plainWords(name, text("name")) ?: return null to "no tool \"$name\""
                }
            }
        return words to null
    }

    // The tools that take no more than a name: the web project and the migrations.
    private fun plainWords(
        tool: String,
        name: String?,
    ): List<String>? =
        when (tool) {
            "add_web_project" -> listOf("web", "add")
            "sync_web_client" -> listOf("web", "sync")
            "add_migration" -> listOf("migrations", "add", name!!)
            "apply_migrations" -> listOf("migrations", "apply")
            else -> null
        }

    // The report of db adopt, and after it what it would show a person: the statements, the server and the database.
    private fun shown(
        words: List<String>,
        folder: Path,
    ): McpSchema.CallToolResult {
        val statements = ByteArrayOutputStream()
        val result = run(words, false, folder, to = hosting.showingTo(PrintStream(statements, true, Charsets.UTF_8)))
        val text = Redactor.redact(statements.toString(Charsets.UTF_8))
        return if (text.isEmpty()) result else Results.adding(result, text)
    }

    private fun run(
        words: List<String>,
        dryRun: Boolean,
        folder: Path,
        before: McpSchema.CallToolResult? = null,
        to: HostingEnvironment = hosting,
    ): McpSchema.CallToolResult {
        val out = ByteArrayOutputStream()
        val all = words + "--json" + (if (dryRun) listOf("--dry-run") else emptyList())
        val code = CliApp(PrintStream(out, true, Charsets.UTF_8), PrintStream(ByteArrayOutputStream()), runner, to).run(all, folder)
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
                "eolent action add" to "add_action",
                "eolent job add" to "add_job",
                "eolent client add" to "add_client",
                "eolent attachments add" to "add_attachments",
                "eolent history add" to "add_history",
                "eolent bulk add" to "add_bulk",
                "eolent import add" to "add_import",
                "eolent entity soft-delete" to "soft_delete_entity",
                "eolent new" to "new_application",
                "eolent login status" to "login_status",
                "eolent deploy" to "deploy",
                "eolent db import" to "import_database",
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
@Suppress("TooManyFunctions")
internal object Inputs {
    private val providers = setOf("postgresql", "mysql")

    // The boolean inputs of the write tools: a value that is not true, false or null (the text "true", 1) is refused, so
    // a mistyped dryRun never falls back to a real run.
    private val flags =
        listOf(
            "dryRun",
            "web",
            "here",
            "ui",
            "delete",
            "hardDelete",
            "noCreate",
            "noUpdate",
            "lookup",
            "runPermission",
            "attachments",
            "import",
            "confirmMigrations",
            "includeLarge",
            "wait",
        )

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

            else -> {
                toolProblem(name, arguments) ?: fieldProblem(arguments["fields"]) ?: fieldProblem(arguments["request"], "request")
            }
        }
    }

    // The inputs one tool reads its own way: auth (a web sign-in or a client's key), tenancy, lookup entities.
    private fun toolProblem(
        name: String,
        arguments: Map<String, Any?>,
    ): String? {
        val auth = Arguments.text(arguments, "auth")
        val tenancy = Arguments.text(arguments, "tenancy")
        return when {
            name == "new_application" && auth != null && auth !in webAuths -> {
                "auth is oidc, own or proxy"
            }

            name == "add_client" && auth != null && auth !in clientAuths -> {
                "auth is none, key, bearer or basic"
            }

            name == "new_application" && tenancy != null && tenancy !in tenancies -> {
                "tenancy is single or multi"
            }

            name == "add_module" || name == "add_entity" -> {
                LookupInputs.problem(arguments)
            }

            name == "deploy" -> {
                deployProblem(arguments)
            }

            else -> {
                null
            }
        }
    }

    /** The command line words of deploy: the strings are passed as values, never joined into one word. */
    fun deployWords(arguments: Map<String, Any?>): List<String> {
        val words = mutableListOf<String>()
        words += listOf("--timeout", (Arguments.number(arguments, "timeoutMinutes") ?: DEFAULT_DEPLOY_MINUTES).coerceAtLeast(1).toString())
        Arguments.text(arguments, "app")?.let { words += listOf("--app", it) }
        Arguments.text(arguments, "server")?.let { words += listOf("--server", it) }
        strings(arguments["settings"]).forEach { words += listOf("--set", it) }
        strings(arguments["secrets"]).forEach { words += listOf("--secret", it) }
        for (name in listOf("confirmMigrations", "noCreate", "includeLarge")) words += flag(arguments, name)
        if (arguments["wait"] == false) words += "--no-wait"
        return words
    }

    private fun strings(value: Any?): List<String> = (value as? List<*>).orEmpty().filterIsInstance<String>()

    // The lists of deploy hold texts only, and a name that begins with -- would be read as an option by the command line.
    @Suppress("CyclomaticComplexMethod")
    private fun deployProblem(arguments: Map<String, Any?>): String? {
        for (input in listOf("settings", "secrets")) {
            val value = arguments[input] ?: continue
            val list = value as? List<*>
            if (list == null || list.any { it !is String }) return "$input is a list of texts"
            if (list.any { (it as String).startsWith("--") }) return "an item of $input cannot start with --"
        }
        val minutes = arguments["timeoutMinutes"]
        return when {
            arguments["app"] != null && arguments["app"] !is String -> "app is a short name (a text)"
            arguments["server"] != null && arguments["server"] !is String -> "server is the Console's address (a text)"
            minutes != null && (minutes !is Number || minutes.toDouble() % 1 != 0.0) -> "timeoutMinutes is a whole number of minutes"
            else -> null
        }
    }

    private const val DEFAULT_DEPLOY_MINUTES = 10

    /**
     * The command line words of an entity's options: plural, fields, ui and the native operations left out (noCreate,
     * noUpdate), and with [operations] (add_entity's schema declares them, add_module's does not) delete.
     */
    fun entityWords(
        arguments: Map<String, Any?>,
        operations: Boolean,
    ): List<String> {
        val words = mutableListOf<String>()
        Arguments.text(arguments, "plural")?.let { words += listOf("--plural", it) }
        fields(arguments["fields"]).forEach { words += listOf("--field", it) }
        words += flag(arguments, "ui")
        words += LookupInputs.words(arguments)
        for (name in listOf("noCreate", "noUpdate")) words += flag(arguments, name)
        // Left out or null: the command line's default.
        (arguments["import"] as? Boolean)?.let { words += if (it) "--import" else "--no-import" }
        if (!operations) return words
        Arguments.text(arguments, "linesOf")?.let { words += listOf("--lines-of", it) }
        Arguments.text(arguments, "total")?.let { words += listOf("--total", it) }
        Arguments.text(arguments, "key")?.let { words += listOf("--key", it) }
        Arguments.text(arguments, "keyWithin")?.let { words += listOf("--key-within", it) }
        words += flag(arguments, "delete")
        words += flag(arguments, "hardDelete")
        words += flag(arguments, "attachments")
        words += flag(arguments, "history")
        words += flag(arguments, "bulk")
        Arguments.text(arguments, "deletePermission")?.let { words += listOf("--delete-permission", it) }
        return words
    }

    /** The command line words of add_action's request (one --request of name:type[:options] items) and response. */
    fun actionWords(arguments: Map<String, Any?>): List<String> {
        val words = mutableListOf<String>()
        if (arguments["collection"] == true) words += "--collection"
        fields(arguments["request"]).takeIf { it.isNotEmpty() }?.let { words += listOf("--request", it.joinToString(",")) }
        Arguments.text(arguments, "response")?.let { words += listOf("--response", it) }
        return words
    }

    /** The command line words of add_job's or add_client's options, by [tool]. */
    fun optionWords(
        tool: String,
        arguments: Map<String, Any?>,
    ): List<String> {
        val options =
            if (tool == "add_job") {
                listOf("tenancy" to "--tenancy", "cron" to "--cron", "timeZone" to "--time-zone", "calendar" to "--calendar")
            } else {
                listOf("baseAddress" to "--base-address", "auth" to "--auth", "header" to "--header")
            }
        val words = options.flatMap { (input, option) -> Arguments.text(arguments, input)?.let { listOf(option, it) }.orEmpty() }
        if (tool != "add_job") return words
        val permission = if (arguments["runPermission"] == false) listOf("--no-run-permission") else emptyList()
        val queue = if (arguments["queue"] == true) listOf("--queue") else emptyList()
        return words + permission + queue
    }

    private val webAuths = setOf("oidc", "own", "proxy")
    private val tenancies = setOf("single", "multi")
    private val clientAuths = setOf("none", "key", "bearer", "basic")

    private fun requiredOf(name: String): List<String> =
        when (name) {
            "new_application", "add_migration" -> listOf("name")
            "add_module" -> listOf("name", "entity")
            "add_entity" -> listOf("entity", "module")
            "add_import" -> listOf("module", "entity")
            "add_bulk" -> listOf("module", "entity")
            "add_job" -> listOf("module", "name")
            "add_action" -> listOf("module", "entity", "verb")
            "add_client" -> listOf("module", "service")
            else -> emptyList()
        }

    // A field's name, type and reference become parts of the command line's name:type:option text, so none may hold the
    // separator: Project:12 would add an option the caller did not set as one. The command line checks everything else.
    private fun fieldProblem(
        fields: Any?,
        input: String = "fields",
    ): String? {
        if (fields == null) return null
        val list = fields as? List<*> ?: return "$input is a list of fields"
        for (field in list) {
            val map = field as? Map<*, *> ?: return "every field needs a name and a type"
            val name = map["name"] as? String
            val type = map["type"] as? String
            if (name.isNullOrEmpty() || type.isNullOrEmpty()) return "every field needs a name and a type"
            optionProblem(name, map)?.let { return it }
            valuesProblem(name, map)?.let { return it }
            if (listOf(name, type, map["reference"] as? String).any { it?.contains(':') == true || it?.contains(',') == true }) {
                return "the field \"$name\" has a ':' or ',' in its name, type or reference; each is one " +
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
            listOf("required", "server", "sortable", "filterable").any { option -> field[option].let { it != null && it !is Boolean } } -> {
                "the field \"$name\": required, server, sortable and filterable are true or false"
            }

            notWhole != null -> {
                "the field \"$name\": $notWhole is a whole number"
            }

            else -> {
                textOptionProblem(name, field)
            }
        }
    }

    private fun textOptionProblem(
        name: String,
        field: Map<*, *>,
    ): String? =
        when {
            field["group"].let { it != null && (it !is String || ':' in it) } -> {
                "the field \"$name\": group is the title of a group: letters, digits and spaces"
            }

            field["reference"].let { it != null && it !is String } -> {
                "the field \"$name\": reference is an entity name"
            }

            else -> {
                null
            }
        }

    // values and default become ":values=A|B:default=A": a code holds neither separator. PascalCase and the length are
    // checked by the command line, which names values too.
    private fun valuesProblem(
        name: String,
        field: Map<*, *>,
    ): String? {
        val values = field["values"]
        val default = field["default"]
        val codes = (values as? List<*>)?.takeIf { list -> list.all { it is String } }?.map { it as String }
        return when {
            values != null && codes == null -> "the field \"$name\": values is a list of codes (strings)"

            codes != null && codes.isEmpty() -> "the field \"$name\": values needs at least one code"

            codes != null &&
                codes.any {
                    Regex(
                        "[:|]",
                    ).containsMatchIn(it)
                }
            -> "the field \"$name\": a code in values is one PascalCase word"

            default != null && default !is String -> "the field \"$name\": default is one of the values"

            default != null && codes == null -> "the field \"$name\": default needs values"

            default != null && default !in codes.orEmpty() -> "the field \"$name\": default must be one of the values"

            else -> null
        }
    }

    private fun fields(fields: Any?): List<String> =
        (fields as? List<*>).orEmpty().filterIsInstance<Map<*, *>>().map { field ->
            buildString {
                append(field["name"]).append(':').append(field["type"])
                if (field["required"] == true) append(":required")
                if (field["server"] == true) append(":server")
                if (field["sortable"] == true) append(":sortable")
                if (field["filterable"] == true) append(":filterable")
                (field["length"] as? Number)?.let { append(':').append(it.toInt()) }
                val precision = field["precision"] as? Number
                val scale = field["scale"] as? Number
                if (precision != null || scale != null) {
                    append(
                        ":precision=",
                    ).append(precision?.toInt() ?: DEFAULT_PRECISION).append(',').append(scale?.toInt() ?: DEFAULT_SCALE)
                }
                (field["reference"] as? String)?.let { append(":ref=").append(it) }
                (field["values"] as? List<*>)?.let { append(":values=").append(it.joinToString("|")) }
                (field["default"] as? String)?.let { append(":default=").append(it) }
                (field["group"] as? String)?.let { append(":group=").append(it) }
            }
        }

    private const val DEFAULT_PRECISION = 18
    private const val DEFAULT_SCALE = 4
}

/** `lookup` and `rows` of add_module and add_entity: the checks of the hub's tools contract, and the command line's words. */
internal object LookupInputs {
    /** Rows need lookup, and a lookup takes no fields. */
    fun problem(arguments: Map<String, Any?>): String? {
        val rows = arguments["rows"]
        if (rows != null && rows !is List<*>) return "rows is a list of rows"
        val list = rows.orEmpty()
        val lookup = arguments["lookup"] == true
        return when {
            !lookup && list.isNotEmpty() -> "rows belong to a lookup: give lookup true"
            lookup && !(arguments["fields"] as? List<*>).isNullOrEmpty() -> LOOKUP_FIELDS
            else -> list.firstNotNullOfOrNull(::rowProblem)
        }
    }

    /** `--lookup`, and `--row Code[=Name]` for each row. */
    fun words(arguments: Map<String, Any?>): List<String> {
        val rows = (arguments["rows"] as? List<*>).orEmpty().filterIsInstance<Map<*, *>>()
        return Inputs.flag(arguments, "lookup") + rows.flatMap { listOf("--row", rowText(it)) }
    }

    private const val LOOKUP_FIELDS = "a lookup's fields are name, code and sortOrder: leave out fields"

    private fun rowText(row: Map<*, *>): String = listOfNotNull(row["code"] as String, row["name"] as? String).joinToString("=")

    // A row becomes the command line's Code=Name: the code may not hold the separator; the command line checks the rest.
    private fun rowProblem(row: Any?): String? {
        val map = row as? Map<*, *>
        val code = map?.get("code") as? String
        val name = map?.get("name")
        return when {
            code.isNullOrEmpty() -> "every row needs a code"
            code.contains('=') -> "the code of the row \"$code\" cannot contain '=': a row is Code=Name, so give the name as name"
            name != null && (name !is String || name.isBlank()) -> "the name of the row \"$code\" is a text of 1 or more characters"
            else -> null
        }
    }
}
