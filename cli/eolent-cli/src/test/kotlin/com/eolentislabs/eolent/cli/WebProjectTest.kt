package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The entity definitions, `--ui` and `eolent web`, with the programs they run (node, npx, gradlew) replaced by a fake. */
class WebProjectTest {
    private val app = Files.createTempDirectory("eolent-web-test")
    private val mapper = JsonMapper.builder().build()
    private val runs = mutableListOf<List<String>>()
    private var node = "v22.18.0"
    private val env = mutableMapOf<String, String>()
    private var webAnswer =
        """{"command":"x","ok":true,"dryRun":false,"error":null,""" +
            """"steps":[{"action":"edit","target":"web/a.tsx","status":"done"}]}"""

    private val runner =
        ToolRunner { command, _ ->
            runs += command
            when {
                command.first().startsWith("node") -> {
                    ToolResult(0, node, "")
                }

                command.first().endsWith("gradlew") || command.first().endsWith("gradlew.bat") -> {
                    app.resolve(WebCommand.OPENAPI).also { it.parent.createDirectories() }.writeText("{}")
                    ToolResult(0, "", "")
                }

                else -> {
                    ToolResult(0, webAnswer, "")
                }
            }
        }

    init {
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        app.resolve("settings.gradle.kts").writeText("$anchor their includes below this line).\n")
        app.resolve("build.gradle.kts").writeText("$anchor one line per module below this one).\n")
    }

    @AfterTest
    fun clean() {
        app.toFile().deleteRecursively()
    }

    private fun eolent(vararg args: String): Pair<Int, JsonNode> {
        val out = ByteArrayOutputStream()
        val code =
            CliApp(
                PrintStream(out),
                PrintStream(ByteArrayOutputStream()),
                runner,
                webEnvironment = env,
            ).run(args.toList() + "--json", app)
        return code to mapper.readTree(out.toString())
    }

    private fun definition(entity: String): JsonNode = mapper.readTree(app.resolve("modules/tracker/entities/$entity.json").readText())

    @Test
    fun `every entity gets its definition, with this stack's paths and its references' pickers`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project").first)
        val (code, report) =
            eolent(
                "entity",
                "add",
                "WorkItem",
                "--module",
                "Tracker",
                "--field",
                "title:string:required:120",
                "--field",
                "projectId:guid:ref=Project",
            )
        assertEquals(0, code, report.toString())
        val item = definition("WorkItem")
        assertEquals("work-items", item["apiPath"].asString())
        assertEquals("workItemId", item["idParam"].asString())
        assertEquals("trackerWorkItems", item["operationPrefix"].asString())
        assertEquals(120, item["fields"][0]["length"].asInt())
        assertEquals("Project", item["fields"][1]["reference"].asString())
        val project = item["references"]["projectId"]
        val target = listOf("entity", "apiPath", "idParam", "display", "plural").map { project[it].asString() }
        assertEquals(listOf("Project", "projects", "projectId", "name", "Projects"), target)
        assertEquals(2, item["definitionVersion"].asInt())
        assertTrue(runs.isEmpty(), "nothing runs without --ui")
    }

    @Test
    fun `the definition says the places of an amount`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project").first)
        val (code, report) = eolent("entity", "add", "Cost", "--module", "Tracker", "--field", "amount:decimal:required:precision=10,3")
        assertEquals(0, code, report.toString())
        assertEquals(3, definition("Cost")["fields"][0]["scale"].asInt())
    }

    @Test
    fun `a field of values goes into the definition, and its labels into the module's catalogs`() {
        val (code, report) =
            eolent(
                "module",
                "add",
                "Tracker",
                "--entity",
                "Ticket",
                "--field",
                "title:string:required",
                "--field",
                "status:string:required:20:values=Open|InProgress|Closed:default=Open",
            )
        assertEquals(0, code, report.toString())
        val status = definition("Ticket")["fields"][1]
        assertEquals("Open|InProgress|Closed", status["values"].joinToString("|") { it.asString() })
        assertEquals("Open", status["default"].asString())
        val resources = "modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker"
        val manifest = mapper.readTree(app.resolve("$resources/module.json").readText())
        assertEquals("i18n/en.json i18n/cs.json", manifest["localization"]["resources"].joinToString(" ") { it.asString() })
        for (culture in listOf("en", "cs")) {
            val messages = mapper.readTree(app.resolve("$resources/i18n/$culture.json").readText())
            assertEquals("In progress", messages["Tracker.Tickets.Status.InProgress"].asString())
        }
    }

    @Test
    fun `a lookup has its own fields and starting rows as a tenant seed, and a reference to it says so`() {
        val (code, report) =
            eolent(
                "module",
                "add",
                "Tracker",
                "--entity",
                "Priority",
                "--plural",
                "Priorities",
                "--lookup",
                "--row",
                "Low",
                "--row",
                "High=Very high",
            )
        assertEquals(0, code, report.toString())
        val priority = definition("Priority")
        assertTrue(priority["lookup"].asBoolean())
        assertEquals("name code sortOrder", priority["fields"].joinToString(" ") { it["name"].asString() })
        val rows =
            app
                .resolve(
                    "modules/tracker/tracker-application/src/main/kotlin/com/example/tickets/tracker/application/Priorities.kt",
                ).readText()
        assertTrue(rows.contains("class PrioritiesStartingRows(") && rows.contains(") : TenantSeed {"), rows)
        assertTrue(rows.contains("""mapOf<String, Any?>("code" to "High", "name" to "Very high", "sortOrder" to 20)"""), rows)
        assertEquals(
            0,
            eolent(
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "priorityId:guid:ref=Priority",
            ).first,
        )
        assertTrue(definition("Ticket")["references"]["priorityId"]["lookup"].asBoolean())
        assertEquals(null, definition("Ticket")["lookup"])
    }

    @Test
    fun `a lookup takes no fields, and a row needs a lookup`() {
        val (withField, why) = eolent("module", "add", "Tracker", "--entity", "Priority", "--lookup", "--field", "x:string:required")
        assertEquals(1, withField)
        assertTrue(why["error"].asString().contains("leave out --field"))
        val (withoutLookup, because) = eolent("module", "add", "Tracker", "--entity", "Priority", "--row", "Low")
        assertEquals(1, withoutLookup)
        assertTrue(because["error"].asString().contains("give --lookup too"))
        val (twice, again) = eolent("module", "add", "Tracker", "--entity", "Priority", "--lookup", "--row", "Low", "--row", "Low")
        assertEquals(1, twice)
        assertTrue(again["error"].asString().contains("given twice"))
    }

    @Test
    fun `a reference without the target's definition takes its plural from the manifest`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Person", "--plural", "People").first)
        Files.delete(app.resolve("modules/tracker/entities/Person.json"))
        val (code, report) =
            eolent(
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "ownerId:guid:ref=Person",
            )
        assertEquals(0, code, report.toString())
        assertEquals("People", definition("Ticket")["references"]["ownerId"]["plural"].asString())
    }

    @Test
    fun `a reference to an entity without a definition works for the backend, and stops --ui`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project").first)
        Files.delete(app.resolve("modules/tracker/entities/Project.json"))
        val fields = arrayOf("--field", "title:string:required:120", "--field", "projectId:guid:ref=Project")
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        val (refused, why) = eolent("entity", "add", "Ticket", "--module", "Tracker", *fields, "--ui")
        assertEquals(1, refused)
        assertTrue(why["error"].asString().contains("Project.json is missing"))
        val (code, report) = eolent("entity", "add", "Ticket", "--module", "Tracker", *fields)
        assertEquals(0, code, report.toString())
        val project = definition("Ticket")["references"]["projectId"]
        assertEquals("projects", project["apiPath"].asString())
        assertTrue(report["next"].any { it.asString().contains("check the picker names of Project") })
    }

    @Test
    fun `--ui needs the web project, and writes the screens through eolent-web`() {
        val (refused, report) = eolent("module", "add", "Tracker", "--entity", "Project", "--ui")
        assertEquals(1, refused)
        assertTrue(report["error"].asString().contains("eolent web add first"))
        assertFalse(app.resolve("modules/tracker").exists(), "nothing was written")
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        val (code, written) = eolent("module", "add", "Tracker", "--entity", "Project", "--ui")
        assertEquals(0, code, written.toString())
        val screens = runs.last()
        assertEquals(listOf("--yes", "--package", "@eolent/web@0.2.0-alpha.20", "eolent-web", "screens"), screens.subList(1, 6))
        assertTrue(screens.containsAll(listOf("--definition", "modules/tracker/entities/Project.json", "--web", "web", "--json")))
        assertTrue(written["steps"].any { it["target"].asString() == "web/a.tsx" })
    }

    @Test
    fun `--ui with long text or a group needs an @eolent web that knows them`() {
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        for (field in listOf("body:text", "note:string:group=Notes")) {
            val arguments = arrayOf("module", "add", "Tracker", "--entity", "Project", "--field", "title:string:required")
            val (refused, report) = eolent(*arguments, "--field", field, "--ui")
            assertEquals(1, refused)
            assertTrue(report["error"].asString().contains(FIRST_LONG_TEXT_WEB), report.toString())
            assertFalse(app.resolve("modules/tracker").exists(), "nothing was written")
        }
        env["EOLENT_WEB_PACKAGE"] = "/tmp/eolent-web.tgz"
        val (code, written) = eolent("module", "add", "Tracker", "--entity", "Project", "--field", "body:text", "--ui")
        assertEquals(0, code, written.toString())
    }

    @Test
    fun `entity soft-delete changes the screens too, or says that it cannot`() {
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project", "--delete", "--hard-delete", "--ui").first)
        val before = runs.size
        val (code, report) = eolent("entity", "soft-delete", "Tracker", "Project")
        assertEquals(0, code, report.toString())
        assertTrue(definition("Project")["softDelete"].asBoolean())
        assertEquals(before, runs.size, "this release's @eolent/web has no soft-delete")
        assertTrue(report["next"].toString().contains("EOLENT_WEB_PACKAGE"), report.toString())

        env["EOLENT_WEB_PACKAGE"] = "/tmp/eolent-web.tgz"
        val (again, converted) = eolent("entity", "soft-delete", "Tracker", "Project")
        assertEquals(0, again, converted.toString())
        assertTrue(runs.last().containsAll(listOf("eolent-web", "soft-delete", "modules/tracker/entities/Project.json")), runs.toString())
    }

    @Test
    fun `entity soft-delete names the migration also when the screens could not be changed`() {
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        env["EOLENT_WEB_PACKAGE"] = "/tmp/eolent-web.tgz"
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project", "--delete", "--hard-delete", "--ui").first)
        webAnswer = """{"command":"soft-delete","ok":false,"dryRun":false,"steps":[],"error":"the file was edited"}"""

        val (code, report) = eolent("entity", "soft-delete", "Tracker", "Project")

        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("the file was edited"), report.toString())
        assertTrue(report["next"].toString().contains("eolent migrations apply"), report.toString())
    }

    @Test
    fun `an old Node, or a failed eolent-web, is reported`() {
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        node = "v20.11.1"
        val (old, report) = eolent("module", "add", "Tracker", "--entity", "Project", "--ui")
        assertEquals(1, old)
        assertTrue(report["error"].asString().contains("Node.js 22.18 or newer; node is v20.11.1"))
        node = "v24.1.0"
        webAnswer =
            """{"command":"screens","ok":false,"dryRun":false,"steps":[],""" +
            """"error":"1 file(s) already exist with other content; nothing was written"}"""
        val (failed, failure) = eolent("module", "add", "Tracker", "--entity", "Project", "--ui")
        assertEquals(1, failed)
        assertTrue(failure["error"].asString().contains("nothing was written"))
    }

    @Test
    fun `web add behind a proxy asks for the variant and names the proxy's issuer`() {
        // This release's @eolent/web (libs.versions.toml) is the first with the variant, so nothing is refused;
        // the refusal of an older one is the next test.
        val (added, report0) = eolent("web", "add", "--auth", "proxy")
        assertEquals(0, added, report0.toString())
        assertTrue(runs.last().containsAll(listOf("add", "--auth", "proxy")), runs.last().toString())
        assertEquals(2, eolent("web", "add", "--auth", "cookie").first)

        // A packed @eolent/web that has it (EOLENT_WEB_PACKAGE).
        val packed = WebTool(runner, mapOf("EOLENT_WEB_PACKAGE" to "/tmp/eolent-web-0.2.0-alpha.7.tgz"))
        val report = WebCommand(Args.parse(listOf("web", "add", "--auth", "proxy")), app, packed, runner).run()
        assertTrue(report.ok, report.toString())
        assertTrue(runs.last().containsAll(listOf("add", "--auth", "proxy")))
        assertTrue(report.next.toString().contains("EOLENT_JWT_ISSUER_URI"), report.toString())
    }

    @Test
    fun `the proxy check passes an @eolent web that has the variant, and refuses an older one with what to change`() {
        val tool = WebTool(runner, emptyMap())
        assertEquals(null, tool.proxyProblem(FIRST_PROXY_WEB))
        assertEquals(null, tool.proxyProblem("0.3.0-alpha.1"))
        val old = tool.proxyProblem("0.2.0-alpha.6")
        assertTrue(old != null && old.contains(FIRST_PROXY_WEB) && !old.contains("null"), old.toString())
        assertEquals(null, WebTool(runner, mapOf("EOLENT_WEB_PACKAGE" to "/tmp/web.tgz")).proxyProblem("0.2.0-alpha.6"))
    }

    @Test
    fun `screens of a JSON field need an @eolent web that knows the type`() {
        val tool = WebTool(runner, emptyMap())
        val fields = EntityField.parseAll(listOf("name:string", "attributes:json")).first
        assertEquals(null, tool.fieldsProblem(fields, FIRST_JSON_WEB))
        assertEquals(null, tool.jsonNote("Thing", fields, FIRST_JSON_WEB))
        assertTrue(tool.fieldsProblem(fields, "0.2.0-alpha.20").orEmpty().contains("attributes is a JSON field"))
        assertTrue(tool.jsonNote("Thing", fields, "0.2.0-alpha.20").orEmpty().contains(FIRST_JSON_WEB))
    }

    @Test
    fun `versions compare as SemVer with alpha, beta and rc`() {
        assertTrue(isOlder("0.2.0-alpha.6", "0.2.0-alpha.7"))
        assertTrue(isOlder("0.2.0-alpha.10", "0.2.0-beta.1"))
        assertTrue(isOlder("0.2.0-rc.3", "0.2.0"))
        assertTrue(!isOlder("0.2.0-alpha.7", "0.2.0-alpha.7"))
        assertTrue(!isOlder("0.3.0-alpha.1", "0.2.0-alpha.7"))
        assertTrue(!isOlder("unknown", "0.2.0-alpha.7"))
    }

    @Test
    fun `web add points the web project at this host, and web sync exports the API first`() {
        val (code, report) = eolent("web", "add", "--auth", "own")
        assertEquals(0, code, report.toString())
        val add = runs.last()
        val expected =
            listOf("add", "--name", "Tickets", "--api-url", "http://localhost:8081", "--auth", "own", "--eolent-version", "0.2.0-alpha.20")
        assertTrue(add.containsAll(expected))
        assertTrue(report["next"].any { it.asString().startsWith("write the login, POST /api/v1/login") })
        assertEquals(1, eolent("web", "sync").first, "no web project yet")
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        val (synced, sync) = eolent("web", "sync")
        assertEquals(0, synced, sync.toString())
        assertTrue(runs.any { it.first().contains("gradlew") && "eolentOpenApi" in it })
        assertTrue(runs.last().containsAll(listOf("sync", "--openapi", "build/openapi/v1.json")))
        assertEquals(2, eolent("web", "frobnicate").first)
        val (dry, planned) = eolent("web", "add", "--dry-run")
        assertEquals(0, dry)
        assertEquals("planned", planned["steps"][0]["status"].asString())
    }

    @Test
    fun `import add and web sync put the button into a screen written before the import`() {
        env["EOLENT_WEB_PACKAGE"] = "/tmp/eolent-web.tgz"
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Project", "--no-import").first)
        app
            .resolve("web")
            .createDirectories()
            .resolve("package.json")
            .writeText("{}")
        val screens = app.resolve("web/src/modules/tracker").createDirectories()
        screens.resolve("project.tsx").writeText("// the screen")

        val (code, report) = eolent("import", "add", "Tracker", "--entity", "Project")
        assertEquals(0, code, report.toString())
        val added = runs.last()
        assertTrue(added.containsAll(listOf("eolent-web", "import", "--definition", "modules/tracker/entities/Project.json")), "$added")
        assertTrue(report["next"].any { it.asString().startsWith("eolent web sync") })

        runs.clear()
        assertEquals(0, eolent("web", "sync").first)
        assertTrue(runs.last().contains("import"), "$runs")

        // A screen that has the import's file is left alone.
        screens.resolve("project.import.tsx").writeText("// the import")
        runs.clear()
        assertEquals(0, eolent("web", "sync").first)
        assertEquals(0, eolent("import", "add", "Tracker", "--entity", "Project").first)
        assertTrue(runs.none { "import" in it }, "$runs")
    }

    private fun withEntityScreens() {
        app.resolve("web/src/modules/tracker").createDirectories()
        app.resolve("web/package.json").writeText("{}")
        eolent("module", "add", "Tracker", "--entity", "Project")
        app.resolve("web/src/modules/tracker/project.tsx").writeText("// the page\n")
        runs.clear()
    }

    @Test
    fun `action add --collection --ui runs eolent-web collection-action after the files are written`() {
        withEntityScreens()
        env["EOLENT_WEB_PACKAGE"] = "/tmp/eolent-web.tgz"
        val (code, report) =
            eolent(
                "action",
                "add",
                "Tracker",
                "Project",
                "refresh-all",
                "--collection",
                "--response",
                "RefreshResult",
                "--ui",
            )
        assertEquals(0, code, report.toString())
        val button = runs.last()
        assertEquals("collection-action", button[5])
        assertTrue(
            button.containsAll(
                listOf(
                    "--definition",
                    "modules/tracker/entities/Project.json",
                    "--verb",
                    "RefreshAll",
                    "--route",
                    "refresh-all",
                    "--body",
                    "none",
                    "--web",
                    "web",
                    "--json",
                ),
            ),
        )
        assertTrue(report["next"].any { it.asString().startsWith("eolent web sync") })
    }

    @Test
    fun `action add --ui is refused before anything is written when it cannot work`() {
        withEntityScreens()
        val (plain, why) = eolent("action", "add", "Tracker", "Project", "sync", "--ui")
        assertEquals(1, plain)
        assertTrue(why["error"].asString().contains("--ui is for an action on the whole collection"))
        val (required, text) =
            eolent(
                "action",
                "add",
                "Tracker",
                "Project",
                "sync",
                "--collection",
                "--response",
                "R",
                "--request",
                "force:bool:required",
                "--ui",
            )
        assertEquals(1, required)
        assertTrue(text["error"].asString().contains("--ui sends an empty request and force is required"))
        app.resolve("web/src/modules/tracker/project.tsx").toFile().delete()
        val (none, noScreens) = eolent("action", "add", "Tracker", "Project", "sync", "--collection", "--response", "R", "--ui")
        assertEquals(1, none)
        assertTrue(noScreens["error"].asString().contains("has no screens in the web project"))
        assertTrue(runs.none { it.contains("eolent-web") })
    }

    @Test
    fun `a web tool older than the command is refused, unless a package is named`() {
        val tool = WebTool(runner, emptyMap())
        val old = tool.collectionActionProblem("0.2.0-alpha.13")
        assertTrue(old != null && old.contains("needs @eolent/web $FIRST_COLLECTION_ACTION_WEB or later"), old.toString())
        assertEquals(null, tool.collectionActionProblem(FIRST_COLLECTION_ACTION_WEB))
        assertEquals(null, WebTool(runner, mapOf("EOLENT_WEB_PACKAGE" to "/tmp/x.tgz")).collectionActionProblem("0.2.0-alpha.13"))
    }
}
