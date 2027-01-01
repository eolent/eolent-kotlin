package com.eolentislabs.eolent.cli.mcp

import com.eolentislabs.eolent.cli.ToolResult
import com.eolentislabs.eolent.cli.ToolRunner
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper
import io.modelcontextprotocol.spec.McpSchema
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `eolent mcp`: the contract, the read and write tools, confinement and redaction, and the server over stdio. */
class McpServerTest {
    private val mapper = JsonMapper.builder().build()
    private val work = Files.createTempDirectory("eolent-mcp-test")
    private val app = work.resolve("Tickets")
    private val runs = mutableListOf<List<String>>()
    private val runner = ToolRunner { command, _ -> ToolResult(0, "", "").also { runs += command } }

    init {
        app.createDirectories()
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        app.resolve("settings.gradle.kts").writeText("$anchor their includes below this line).\n")
        app.resolve("build.gradle.kts").writeText("$anchor one line per module below this one).\n")
        app.resolve("gradle").createDirectories()
        app.resolve("gradle/libs.versions.toml").writeText(
            "[libraries]\neolent-kernel-web = { module = \"com.eolentislabs.eolent:eolent-kernel-web\", version.ref = \"eolent\" }\n",
        )
        app.resolve("AGENTS.md").writeText("# Tickets\n\n## Tenants\n\nEvery ticket belongs to one tenant.\n")
    }

    @AfterTest
    fun clean() {
        work.toFile().deleteRecursively()
    }

    // The sign-ins of the tests are in a folder of their own, never the person's ~/.eolent.
    private val hosting = HostingEnvironment(homeFolder = work.resolve("home"), variable = { null })

    private fun server(allowDatabase: Boolean = false) = McpCommand(app, allowDatabase, runner, hosting)

    private fun call(
        name: String,
        arguments: Map<String, Any?> = emptyMap(),
    ): Pair<Boolean, JsonNode?> {
        val result = server().call(name, arguments)
        val text = (result.content().single() as McpSchema.TextContent).text()
        return result.isError to runCatching { mapper.readTree(text) }.getOrNull()
    }

    // What binds across stacks: the names, the input schemas without their descriptions, and the annotations.
    private fun contract(tools: JsonNode): Map<String, JsonNode> =
        tools.associate { tool ->
            val copy = tool.deepCopy() as ObjectNode
            copy.remove("description")
            withoutDescriptions(copy["inputSchema"])
            tool["name"].asString() to copy
        }

    private fun withoutDescriptions(node: JsonNode?) {
        when (node) {
            is ObjectNode -> {
                node.remove("description")
                node.forEach(::withoutDescriptions)
            }

            is ArrayNode -> {
                node.forEach(::withoutDescriptions)
            }

            else -> {}
        }
    }

    @Test
    fun `the tools are the hub's contract, and apply_migrations only with --allow-database`() {
        val hub = mapper.readTree(javaClass.getResource("/hub-spec/tools.v1.json")!!.readText())
        val json = JacksonMcpJsonMapper(mapper)
        val served = mapper.readTree(json.writeValueAsString(server().tools()))
        assertEquals(contract(hub), contract(served))
        assertEquals(23, served.size())
        val withDatabase = server(allowDatabase = true).tools().map { it.name() }
        assertEquals("apply_migrations", (withDatabase - served.toList().map { it["name"].asString() }.toSet()).single())
        val (refused, _) = call("apply_migrations")
        assertTrue(refused, "not offered, not answered")
    }

    @Test
    fun `login_status is read only and says nobody is signed in, and deploy refuses what the command line refuses`() {
        val tools = mapper.readTree(JsonMapper.builder().build().writeValueAsString(server().tools()))
        val loginStatus = tools.single { it["name"].asString() == "login_status" }["annotations"]
        assertTrue(loginStatus["readOnlyHint"].asBoolean())
        val deployAnnotations = tools.single { it["name"].asString() == "deploy" }["annotations"]
        assertTrue(deployAnnotations["destructiveHint"].asBoolean() && deployAnnotations["openWorldHint"].asBoolean())
        assertFalse(deployAnnotations["idempotentHint"].asBoolean() || deployAnnotations["readOnlyHint"].asBoolean())

        val (status, report) = call("login_status")
        assertFalse(status)
        assertContains(report!!["error"].asString(), "Not signed in")
        assertFalse(report.toString().contains("token", ignoreCase = true) && report.toString().contains("eyJ"))

        val (refused, why) = call("deploy", mapOf("app" to "Console", "dryRun" to true))
        assertTrue(refused)
        assertContains(why!!["error"].asString(), "short name")
        val (badList, _) = call("deploy", mapOf("settings" to listOf("--server=x")))
        assertTrue(badList)
        assertTrue(runs.isEmpty())

        val (planned, plan) = call("deploy", mapOf("app" to "tickets", "server" to "https://console.example.test", "dryRun" to true))
        assertFalse(planned, plan.toString())
        assertTrue(plan!!["dryRun"].asBoolean())
        assertContains(plan.toString(), "console.example.test")
    }

    @Test
    fun `soft_delete_entity turns a hard delete into the soft one, and a repeat changes nothing`() {
        val fields = listOf(mapOf("name" to "title", "type" to "string", "required" to true, "length" to 120))
        assertFalse(call("add_module", mapOf("name" to "Tracker", "entity" to "Project", "fields" to fields)).first)
        // A hard delete is a choice (hardDelete); soft_delete_entity turns it into the soft one, and a repeat changes nothing.
        val (hardError, hard) =
            call("add_entity", mapOf("entity" to "Note", "module" to "Tracker", "fields" to fields, "delete" to true, "hardDelete" to true))
        assertFalse(hardError, hard.toString())
        assertEquals(
            listOf("trackerNotesList", "trackerNotesCreate", "trackerNotesGet", "trackerNotesUpdate", "trackerNotesDelete"),
            call("list_operations", mapOf("entity" to "Note")).second!!["operations"].toList().map { it["operationId"].asString() },
        )
        val (softError, soft) = call("soft_delete_entity", mapOf("module" to "Tracker", "entity" to "Note"))
        assertFalse(softError, soft.toString())
        assertTrue(soft.toString().contains("from now on a delete keeps the row"), soft.toString())
        assertTrue(
            call("list_operations", mapOf("entity" to "Note")).second!!["operations"].toList().any {
                it["operationId"].asString() == "trackerNotesPurge"
            },
        )
        val (againError, _) = call("soft_delete_entity", mapOf("module" to "Tracker", "entity" to "Note"))
        assertFalse(againError)
    }

    @Test
    fun `the database tools ask nobody, refuse what is not of this stack and keep their paths in the application`() {
        fun refusal(
            tool: String,
            vararg more: Pair<String, Any?>,
        ): String {
            val result = server().call(tool, mapOf("module" to "Shop", *more))
            assertTrue(result.isError)
            return (result.content().first() as McpSchema.TextContent).text()
        }

        // The variable is not set: the server's input is the protocol's, so nothing is read from it.
        assertContains(
            refusal("import_database", "connection" to "EOLENT_TEST_NOT_SET"),
            "set the environment variable EOLENT_TEST_NOT_SET",
        )
        assertContains(refusal("import_database", "driver" to "../elsewhere/driver.jar"), "driver has to lie in the folder")
        assertContains(refusal("show_adoption", "driver" to "/tmp/driver.jar"), "driver has to lie in the folder")
        assertContains(refusal("show_adoption", "window" to true), "window is not of a Kotlin application")
        assertContains(refusal("import_database", "prefix" to "Acme"), "prefix is not used on Kotlin")
        assertContains(refusal("show_adoption"), "[tool: import_database]")
        assertFalse(app.resolve("import").exists())
    }

    @Test
    fun `add_import and the import argument run the command line's import`() {
        val (made, module) = call("add_module", mapOf("name" to "Tracker", "entity" to "Project", "import" to true))
        assertFalse(made, module.toString())
        assertFalse(call("add_entity", mapOf("entity" to "Note", "module" to "Tracker", "import" to false)).first)
        val operations = { entity: String ->
            call("list_operations", mapOf("entity" to entity)).second!!["operations"].toList().map { it["operationId"].asString() }
        }
        assertTrue("trackerProjectsImport" in operations("Project"))
        assertFalse("trackerNotesImport" in operations("Note"))
        val (error, report) = call("add_import", mapOf("module" to "Tracker", "entity" to "Note"))
        assertFalse(error, report.toString())
        assertTrue("trackerNotesImport" in operations("Note"))
        assertTrue(call("add_import", mapOf("module" to "Tracker")).first)
    }

    @Test
    fun `the write tools run the command line and name the tools beside the commands`() {
        val fields = listOf(mapOf("name" to "title", "type" to "string", "required" to true, "length" to 120))
        val (error, report) = call("add_module", mapOf("name" to "Tracker", "entity" to "Project", "fields" to fields, "dryRun" to true))
        assertFalse(error, report.toString())
        assertTrue(report!!["dryRun"].asBoolean())
        assertFalse(app.resolve("modules/tracker").exists(), "a dry run writes nothing")
        val (made, module) = call("add_module", mapOf("name" to "Tracker", "entity" to "Project", "fields" to fields))
        assertFalse(made, module.toString())
        val options =
            mapOf(
                "entity" to "Comment",
                "module" to "Tracker",
                "delete" to true,
                "noUpdate" to true,
                "deletePermission" to "Moderate",
            )
        val (entityError, entity) = call("add_entity", options)
        assertFalse(entityError, entity.toString())
        val (_, operations) = call("list_operations", mapOf("entity" to "Comment"))
        assertEquals(
            listOf(
                "trackerCommentsList",
                "trackerCommentsCreate",
                "trackerCommentsGet",
                "trackerCommentsDelete",
                "trackerCommentsRestore",
                "trackerCommentsPurge",
            ),
            operations!!["operations"].toList().map { it["operationId"].asString() },
        )
        val status =
            fields + listOf(mapOf("name" to "status", "type" to "string", "values" to listOf("Open", "Closed"), "default" to "Open"))
        val (statusError, withStatus) = call("add_entity", mapOf("entity" to "Ticket", "module" to "Tracker", "fields" to status))
        assertFalse(statusError, withStatus.toString())
        val job = mapOf("module" to "Tracker", "name" to "Cleanup", "cron" to "0 3 * * *", "calendar" to "workingDays:CZ")
        val (jobError, jobReport) = call("add_job", job)
        assertFalse(jobError, jobReport.toString())
        val (queueError, queued) = call("add_job", mapOf("module" to "Tracker", "name" to "Send", "queue" to true))
        assertFalse(queueError, queued.toString())
        val (clientError, clientReport) =
            call("add_client", mapOf("module" to "Tracker", "service" to "Cnb", "baseAddress" to "https://cnb.example", "auth" to "key"))
        assertFalse(clientError, clientReport.toString())
        val manifest = call("get_manifest", mapOf("module" to "Tracker")).second!!
        assertEquals(listOf("Tracker.Cleanup", "Tracker.Send"), manifest["jobs"].toList().map { it["name"].asString() })
        assertTrue(manifest["settings"].toList().any { it["name"].asString() == "Tracker.Cnb.ApiKey" }, manifest.toString())
        val (_, migration) = call("add_migration", mapOf("name" to "AddNote", "provider" to "mysql"))
        // Without --allow-database the tool is not offered, so the step asks the person instead of naming it.
        val step = migration!!["next"].single { it.asString().contains("migrations apply") }.asString()
        assertFalse(step.contains("[tool: apply_migrations]"), step)
        assertTrue(step.contains("ask the person"), step)
        assertTrue(app.resolve("src/main/resources/db/migration/mysql/V4__add_note.sql").exists())
        val (_, modules) = call("list_modules")
        assertEquals(listOf("tracker"), modules!!["modules"].toList().map { it["module"].asString() })
        assertEquals("tracker", call("get_manifest", mapOf("module" to "Tracker")).second!!["name"].asString())
    }

    @Test
    fun `inputs the command line cannot check are refused before anything runs`() {
        val refusals =
            listOf(
                "add_module" to mapOf("name" to "Tracker", "entity" to "Project", "prefix" to "Acme"),
                "add_entity" to
                    mapOf("entity" to "Project", "module" to "Tracker", "fields" to listOf(mapOf("name" to "a:b", "type" to "string"))),
                "add_migration" to mapOf("name" to "X", "provider" to "sqlserver"),
                "new_application" to mapOf("name" to "Other", "eolentVersion" to "9.9.9"),
                "add_entity" to mapOf("entity" to "Project"),
                "add_module" to mapOf("name" to "Tracker", "entity" to "Project", "dryRun" to "true"),
                "add_migration" to mapOf("name" to "X", "dryRun" to 1),
                "add_entity" to
                    mapOf(
                        "entity" to "Project",
                        "module" to "Tracker",
                        "fields" to listOf(mapOf("name" to "a", "type" to "string", "required" to "true")),
                    ),
                "add_entity" to
                    mapOf(
                        "entity" to "Project",
                        "module" to "Tracker",
                        "fields" to listOf(mapOf("name" to "a", "type" to "string", "length" to "120")),
                    ),
            )
        val module = mapOf("module" to "Tracker")
        val more =
            listOf(
                "add_entity" to
                    mapOf(
                        "entity" to "Project",
                        "module" to "Tracker",
                        "fields" to listOf(mapOf("name" to "a", "type" to "string", "default" to "Open")),
                    ),
                "add_entity" to
                    mapOf(
                        "entity" to "Project",
                        "module" to "Tracker",
                        "fields" to listOf(mapOf("name" to "a", "type" to "string", "values" to listOf("Open"), "default" to "Shut")),
                    ),
                "new_application" to mapOf("name" to "Other", "tenancy" to "several"),
                "add_client" to module + mapOf("service" to "Cnb", "auth" to "oidc"),
                "add_client" to module + mapOf("service" to "Cnb", "prefix" to "Acme"),
                "add_job" to module + mapOf("name" to "Load", "runPermission" to "no"),
                "add_job" to mapOf("name" to "Load"),
            )
        for ((tool, arguments) in refusals + more) assertTrue(server().call(tool, arguments).isError, "$tool $arguments")
        assertTrue(runs.isEmpty())
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `a lookup's inputs that break the contract are refused before anything runs`() {
        val priority = mapOf<String, Any?>("entity" to "Priority", "module" to "Tracker")
        val fields = listOf(mapOf("name" to "a", "type" to "string"))
        val refused =
            listOf(
                priority + ("rows" to listOf(mapOf("code" to "High"))) to "rows",
                priority + ("lookup" to true) + ("fields" to fields) to "fields",
                priority + ("lookup" to true) + ("rows" to listOf(mapOf("name" to "High"))) to "needs a code",
                priority + ("lookup" to true) + ("rows" to listOf(mapOf("code" to "A=B"))) to "cannot contain '='",
                priority + ("lookup" to true) + ("rows" to listOf(mapOf("code" to "High", "name" to " "))) to "1 or more characters",
                priority + ("lookup" to true) + ("rows" to "High") to "rows is a list",
                // the command line's own checks, which the server meets before anything is written
                priority + ("lookup" to true) + ("rows" to listOf(mapOf("code" to "high"))) to "PascalCase",
                priority + ("lookup" to true) + ("rows" to listOf(mapOf("code" to "High"), mapOf("code" to "High"))) to "given twice",
            )
        for ((arguments, named) in refused) {
            val result = server().call("add_entity", arguments)
            val text = (result.content().single() as McpSchema.TextContent).text()
            assertTrue(result.isError && text.contains(named), "$arguments: $text")
        }
        assertTrue(runs.isEmpty())
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `add_module makes a first entity without the native create and update`() {
        val mirror = mapOf("name" to "Octo", "entity" to "Product", "noCreate" to true, "noUpdate" to true)
        val (error, report) = call("add_module", mirror)
        assertFalse(error, report.toString())
        val (_, operations) = call("list_operations", mapOf("entity" to "Product"))
        assertEquals(
            listOf("octoProductsList", "octoProductsGet"),
            operations!!["operations"].toList().map { it["operationId"].asString() },
        )
    }

    @Test
    fun `add_entity makes a mirror with a key and server fields, and add_action an action on its rows`() {
        assertFalse(call("add_module", mapOf("name" to "Octo", "entity" to "Product")).first)
        val fields =
            listOf(
                mapOf("name" to "name", "type" to "string", "required" to true),
                mapOf("name" to "code", "type" to "string", "required" to true, "length" to 40),
                mapOf("name" to "state", "type" to "string", "server" to true, "values" to listOf("New", "Done"), "default" to "New"),
            )
        val mirror =
            mapOf(
                "entity" to "Supplier",
                "module" to "Octo",
                "fields" to fields,
                "key" to "code",
                "noCreate" to true,
                "noUpdate" to true,
            )
        val (error, report) = call("add_entity", mirror)
        assertFalse(error, report.toString())
        assertTrue(
            Files
                .readString(
                    app.resolve("src/main/resources/db/migration/postgresql/V2__octo_supplier.sql"),
                ).contains("ux_octo_supplier_code"),
        )
        val request =
            listOf(
                mapOf("name" to "note", "type" to "string", "length" to 200),
                mapOf(
                    "name" to "force",
                    "type" to "bool",
                    "required" to true,
                ),
            )
        val (actionError, action) =
            call(
                "add_action",
                mapOf(
                    "module" to "Octo",
                    "entity" to "Supplier",
                    "verb" to "refresh",
                    "request" to request,
                ),
            )
        assertFalse(actionError, action.toString())
        val (_, operations) = call("list_operations", mapOf("entity" to "Supplier"))
        assertEquals(
            listOf("octoSuppliersList", "octoSuppliersGet", "octoSuppliersRefresh"),
            operations!!["operations"].toList().map { it["operationId"].asString() },
        )
        val guide = call("get_module_guide", mapOf("module" to "Octo")).second!!
        assertTrue(guide["AGENTS.md"].asString().contains("`Supplier` is a mirror"), guide.toString())
        assertTrue(guide["docs/agents/module-guide.md"].asString().contains("action add"))
        assertTrue(call("add_action", mapOf("module" to "Octo", "entity" to "Supplier")).first, "the verb is required")
        assertTrue(call("add_entity", mirror + ("fields" to listOf(mapOf("name" to "name", "type" to "string", "server" to "yes")))).first)
    }

    @Test
    fun `add_module and add_entity make lookups with their starting rows`() {
        val rows = listOf(mapOf("code" to "Low"), mapOf("code" to "High", "name" to "Very high"))
        assertFalse(
            call(
                "add_module",
                mapOf("name" to "Tracker", "entity" to "Priority", "plural" to "Priorities", "lookup" to true, "rows" to rows),
            ).first,
        )
        val application = "modules/tracker/tracker-application/src/main/kotlin/com/example/tickets/tracker/application"
        val seed = app.resolve("$application/Priorities.kt").readText()
        assertTrue(seed.contains("""mapOf<String, Any?>("code" to "Low", "name" to "Low", "sortOrder" to 10)"""), seed)
        assertTrue(seed.contains("""mapOf<String, Any?>("code" to "High", "name" to "Very high", "sortOrder" to 20)"""), seed)
        assertFalse(
            call("add_entity", mapOf("entity" to "Category", "module" to "Tracker", "plural" to "Categories", "lookup" to true)).first,
        )
        assertTrue(app.resolve("modules/tracker/entities/Category.json").readText().contains("\"lookup\" : true"))
    }

    @Test
    fun `the read tools see the application's documents, and never through a link`() {
        val (_, found) = call("search_docs", mapOf("query" to "ticket belongs"))
        assertEquals("AGENTS.md", found!!["results"][0]["path"].asString())
        val (_, read) = call("read_doc", mapOf("path" to "AGENTS.md", "heading" to "Tenants"))
        assertTrue(read!!["text"].asString().contains("one tenant"))
        assertTrue(call("read_doc", mapOf("path" to "../secret.md")).first)

        assertFalse(call("add_module", mapOf("name" to "Tracker", "entity" to "Project")).first)
        val outside = work.resolve("outside.md").also { it.writeText("# Outside\n\nzebracorn notes\n") }
        val (_, written) = call("get_module_guide", mapOf("module" to "tracker"))
        assertTrue(written!!["AGENTS.md"].asString().contains("the Tracker module"), "module add writes the module's guide")
        assertTrue(written["llms.txt"].asString().contains("module.json"), written.toString())
        Files.delete(app.resolve("modules/tracker/AGENTS.md"))
        Files.createSymbolicLink(app.resolve("modules/tracker/AGENTS.md"), outside)
        Files.createSymbolicLink(app.resolve("README.md"), outside)
        val (_, guide) = call("get_module_guide", mapOf("module" to "tracker"))
        assertTrue(guide!!["AGENTS.md"].isNull, "a guide that is a link is not read")
        assertTrue(call("search_docs", mapOf("query" to "zebracorn")).second!!["results"].isEmpty)
        assertFalse(Confinement.noLinkBetween(app, outside))
    }

    @Test
    fun `a document that is not UTF-8 is skipped, and the other tools never read the documents`() {
        Files.write(app.resolve("README.md"), "# Caf\u00e9\n\nna\u00efve zebracorn\n".toByteArray(Charsets.ISO_8859_1))
        assertFalse(call("list_modules").first)
        val (error, found) = call("search_docs", mapOf("query" to "ticket belongs"))
        assertFalse(error, found.toString())
        assertEquals("AGENTS.md", found!!["results"][0]["path"].asString())
    }

    @Test
    fun `a snippet fits a text that lowercasing makes longer`() {
        val index = DocIndex(null, mapOf("guide.md" to "# Guide\n\n" + "\u0130".repeat(200) + " zebracorn here\n"))
        val snippet = index.search("zebracorn", 1)["results"][0]["snippet"].asString()
        assertTrue(snippet.contains("zebracorn"), snippet)
    }

    @Test
    fun `the manifest schema the jar packs is searched, one section per definition`() {
        // The build packs the kernel's copy of the manifest schema under META-INF/eolent/docs/schema.
        val index = DocIndex(null)
        for ((query, definition) in listOf(
            "manifest error arguments" to "error",
            "manifest localization defaultCulture resources" to "localization",
            "setting valueType" to "setting",
        )) {
            val results = index.search(query, 5)["results"]
            val hit = results.firstOrNull { it["path"].asString() == "eolent-docs/schema/module.schema.md" }
            assertTrue(hit != null, results.toString())
            assertEquals("Eolent module manifest: $definition (module.schema.json \$defs/$definition)", hit["heading"].asString())
            val section = index.read("eolent-docs/schema/module.schema.md", hit["heading"].asString()).orEmpty()
            assertTrue(section.contains("```json"), section)
        }
        assertTrue(index.read("eolent-docs/schema/module.schema.md", null).orEmpty().contains("top-level properties"))
    }

    @Test
    fun `the documents of an outside service's client are searched`() {
        val index = DocIndex(null)
        for ((query, path) in listOf(
            "OutgoingCallFailure kind NoAnswer" to "eolent-docs/integrations.md",
            "conditionalHeaders optionalHeaderSettings" to "eolent-docs/integrations.md",
            "setting value types Kotlin type" to "eolent-docs/module-manifest.md",
            "date-time offset supplier" to "eolent-docs/module-manifest.md",
        )) {
            val results = index.search(query, 3)["results"]
            assertTrue(results.any { it["path"].asString() == path }, "$query: $results")
        }
    }

    @Test
    fun `a line with # inside a code block is not a heading`() {
        val text =
            """
            # Guide

            ## Run it

            ````markdown
            ```bash
            # in another terminal:
            ```
            # still code:
            zebracorn start
            ````
            """.trimIndent()
        val found = DocIndex(null, mapOf("guide.md" to text)).search("zebracorn", 1)["results"][0]
        assertEquals("Run it", found["heading"].asString())
    }

    @Test
    fun `secrets are taken out of what the tools return`() {
        val text =
            "jdbc:postgresql://db/app?user=app&password=hunter2 DB_PASSWORD=s3cret spring.datasource.password=p@ss " +
                "eolent.jwt.secret=abc Authorization: Bearer eyJ.x.y" +
                """ {"out":"password: \"q w\" api_key: 'k1' db.password: \"zz\" \"clientSecret\": \"cs1\""} {"password": "pw2"} GITHUB_TOKEN=gh1 aws.private-key=pk1"""
        val redacted = Redactor.redact(text)
        for (secret in listOf(
            "hunter2",
            "s3cret",
            "p@ss",
            "abc ",
            "eyJ",
            "q w",
            "k1",
            "zz",
            "cs1",
            "gh1",
            "pk1",
            "pw2",
        )) {
            assertFalse(redacted.contains(secret), redacted)
        }
        assertNull(Regex("password=[^*]").find(redacted), redacted)
    }

    @Test
    fun `the jar serves the protocol on stdout and nothing else, and stops when stdin closes`() {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val jar = System.getProperty("eolent.cli.jar")
        val process = ProcessBuilder(java, "-jar", jar, "mcp", "--root", app.toString()).start()
        val requests =
            listOf(
                """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},""" +
                    """"clientInfo":{"name":"test","version":"1"}}}""",
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                """{"jsonrpc":"2.0","id":2,"method":"tools/list"}""",
                """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"list_modules","arguments":{}}}""",
            )
        // A slow machine must not fail the test: stop the server only if it hangs.
        val watchdog = Thread { if (!process.waitFor(HANG_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly() }
        watchdog.isDaemon = true
        watchdog.start()
        val stdout = process.inputStream.bufferedReader()
        val answers = mutableListOf<JsonNode>()
        process.outputStream.bufferedWriter().use { writer ->
            requests.forEach { writer.write(it + "\n") }
            writer.flush()
            // The answers are read before stdin closes: the server stops at the end of its input.
            while (answers.size < requests.size - 1) answers.add(mapper.readTree(stdout.readLine() ?: break))
        }
        assertTrue(process.waitFor(STOP_SECONDS, TimeUnit.SECONDS), "the server stops when stdin closes")
        stdout.readLines().forEach { answers.add(mapper.readTree(it)) }
        assertEquals(listOf(1, 2, 3), answers.map { it["id"].asInt() }.sorted(), "every line on stdout is a protocol message")
        assertEquals(23, answers.single { it["id"].asInt() == 2 }["result"]["tools"].size())
        assertEquals(
            "",
            process.errorStream
                .bufferedReader()
                .readText()
                .trim(),
        )
    }

    private companion object {
        const val HANG_SECONDS = 120L
        const val STOP_SECONDS = 20L
    }
}
