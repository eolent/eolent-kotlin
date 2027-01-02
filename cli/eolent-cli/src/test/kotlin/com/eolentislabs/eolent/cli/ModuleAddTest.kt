package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `eolent module add` in an application that `eolent new` made, both through the launcher. */
@Suppress("LargeClass")
class ModuleAddTest {
    private val version = System.getProperty("eolent.cli.version")
    private val jar = Path.of(System.getProperty("eolent.cli.jar"))
    private val work = Files.createTempDirectory("eolent-module-test")
    private val repository = work.resolve("repository")
    private val pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)))
    private val mapper = JsonMapper.builder().build()
    private val app = work.resolve("Tickets")

    init {
        val folder = repository.resolve("com/eolentislabs/eolent/eolent-cli/$version").createDirectories()
        Files.copy(jar, folder.resolve("eolent-cli-$version.jar"))
        val source = Path.of(System.getProperty("eolent.launcher.source")).readText()
        val launcher = TemplateEngine(mapOf("Version" to version, "Sha256" to pin)).render(source)
        work
            .resolve("launcher")
            .createDirectories()
            .resolve("Eolent.java")
            .writeText(launcher)
        // The tests of this class are of a multi application (the default is single): its second tenant is what they use.
        check(eolent(work, "new", "Tickets", "--tenancy", "multi").first == 0) { "eolent new failed" }
    }

    @AfterTest
    fun clean() {
        work.toFile().deleteRecursively()
    }

    private fun eolent(
        folder: Path,
        vararg args: String,
    ): Pair<Int, JsonNode> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val launcher = work.resolve("launcher/Eolent.java").toString()
        val command =
            listOf(java, "-Duser.home=${work.resolve("home")}", "-Deolent.repository=${repository.toUri()}", launcher) + args + "--json"
        val out = work.resolve("out.json")
        val builder =
            ProcessBuilder(
                command,
            ).directory(folder.toFile()).redirectOutput(out.toFile()).redirectError(work.resolve("err.txt").toFile())
        // The applications here are of a version that no repository has: the path check reads their own modules only.
        builder.environment()[ServedPaths.CHECK] = ServedPaths.SOURCES_ONLY
        val process = builder.start()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "eolent did not finish" }
        return process.exitValue() to mapper.readTree(out.readText())
    }

    private fun statuses(report: JsonNode) = (0 until report["steps"].size()).map { report["steps"][it]["status"].asString() }.toSet()

    @Test
    fun `a new entity gets an English plural, and one that is there keeps its own`() {
        assertEquals(0, eolent(app, "module", "add", "Tracker", "--entity", "Category").first)
        assertEquals(0, eolent(app, "entity", "add", "VATClass", "--module", "Tracker").first)
        assertEquals(0, eolent(app, "entity", "add", "Day", "--module", "Tracker").first)
        assertEquals(0, eolent(app, "entity", "add", "Quiz", "--module", "Tracker").first)
        assertEquals(0, eolent(app, "entity", "add", "Box", "--module", "Tracker", "--plural", "Boxs").first)
        assertEquals(0, eolent(app, "entity", "add", "Person", "--module", "Tracker", "--plural", "People").first)
        val (code, repeat) = eolent(app, "entity", "add", "Box", "--module", "Tracker")
        assertEquals(0, code, repeat.toString())
        assertEquals(setOf("skipped"), statuses(repeat))
        val plurals =
            listOf("Category", "VATClass", "Day", "Quiz", "Box").map {
                mapper.readTree(app.resolve("modules/tracker/entities/$it.json").readText())["plural"].asString()
            }
        assertEquals(listOf("Categories", "VATClasses", "Days", "Quizzes", "Boxs"), plurals)

        // It is read from the controller where the definition is gone.
        for (entity in listOf("Box", "Person")) {
            val definition = app.resolve("modules/tracker/entities/$entity.json")
            val written = definition.readText()
            Files.delete(definition)
            assertEquals(0, eolent(app, "entity", "add", entity, "--module", "Tracker").first)
            assertEquals(written, definition.readText())
        }
    }

    @Test
    fun `an entity with long text keeps its plural where the definition is gone`() {
        assertEquals(0, eolent(app, "module", "add", "Tracker", "--entity", "Ticket").first)
        val words = arrayOf("entity", "add", "Person", "--field", "note:text", "--module", "Tracker")
        assertEquals(0, eolent(app, *words, "--plural", "People").first)
        val definition = app.resolve("modules/tracker/entities/Person.json")
        val written = definition.readText()
        Files.delete(definition)
        assertEquals(0, eolent(app, *words).first)
        assertEquals(written, definition.readText())
    }

    @Test
    fun `writes the five layers, the migration for both databases and the test, and wires the module in`() {
        val (code, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(0, code, report.toString())
        for (layer in listOf("domain", "contracts", "application", "infrastructure", "api")) {
            assertTrue(app.resolve("modules/tracker/tracker-$layer/build.gradle.kts").exists(), layer)
        }
        assertTrue(app.resolve("modules/tracker/tracker/build.gradle.kts").exists())
        val manifest =
            mapper.readTree(
                app.resolve("modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json").readText(),
            )
        assertEquals("trackerTicketsCreate", manifest["operations"][1]["operationId"].asString())
        assertEquals("/api/v1/tickets/{ticketId}", manifest["operations"][2]["path"].asString())
        assertTrue(app.resolve("src/main/resources/db/migration/postgresql/V1__tracker_ticket.sql").exists())
        assertTrue(app.resolve("src/main/resources/db/migration/mysql/V1__tracker_ticket.sql").exists())
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/TicketsApiTest.kt").exists())
        assertTrue(app.resolve("settings.gradle.kts").readText().contains("include(\":modules:tracker:tracker-api\")"))
        assertTrue(app.resolve("build.gradle.kts").readText().contains("implementation(project(\":modules:tracker:tracker\"))"))
        val sources =
            Files.walk(app.resolve("modules")).use { files ->
                files.filter { Files.isRegularFile(it) }.map { it.readText() }.toList()
            }
        assertFalse(sources.any { "{{" in it }, "every placeholder is filled")
        // Codex reads at most 32 KiB of AGENTS.md files together: a module's within 8 KiB, with the application's within 30 KiB.
        val guide = Files.size(app.resolve("modules/tracker/AGENTS.md"))
        assertTrue(guide <= 8 * 1024, "the module's AGENTS.md is over 8 KiB")
        assertTrue(
            guide + Files.size(app.resolve("AGENTS.md")) <= 30 * 1024,
            "the AGENTS.md files of the application and a module are over 30 KiB",
        )
    }

    @Test
    fun `the module guide is a short generated block and the module's own text, the reference beside it`() {
        val (code, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(0, code, report.toString())
        val guide = app.resolve("modules/tracker/AGENTS.md").readText()
        val block = guide.substringAfter("<!-- eolent:generated").substringBefore("<!-- eolent:end -->")
        assertTrue(guide.contains("<!-- eolent:end -->") && block.length < guide.length)
        assertTrue(block.toByteArray().size <= 2048, "the generated block is over 2 KiB: ${block.toByteArray().size}")
        assertTrue(guide.contains("docs/agents/module-guide.md"))
        val reference = app.resolve("modules/tracker/docs/agents/module-guide.md").readText()
        assertTrue(reference.contains("action add") && reference.contains("--key"))
        assertTrue(app.resolve("modules/tracker/llms.txt").readText().contains("(docs/agents/module-guide.md)"))
    }

    @Test
    fun `a mirror with a key and server fields gets the unique index, findByKey, remove and a line in the guide`() {
        val (code, report) =
            eolent(
                app,
                "module",
                "add",
                "Supply",
                "--entity",
                "Supplier",
                "--field",
                "name:string:required:200",
                "--field",
                "code:string:required:40",
                "--field",
                "status:string:server:values=Pending|Confirmed:default=Pending",
                "--field",
                "lastError:string:500",
                "--server",
                "lastError",
                "--key",
                "code",
                "--no-create",
                "--no-update",
            )
        assertEquals(0, code, report.toString())
        val postgres = app.resolve("src/main/resources/db/migration/postgresql/V1__supply_supplier.sql").readText()
        assertTrue(postgres.contains("create unique index ux_supply_supplier_code on supply_supplier (tenant_id, code);"), postgres)
        val mysql = app.resolve("src/main/resources/db/migration/mysql/V1__supply_supplier.sql").readText()
        assertTrue(mysql.contains("unique index ux_supply_supplier_code (tenant_id, code)"), mysql)
        val base = "modules/supply/supply-application/src/main/kotlin/com/example/tickets/supply/application"
        val store = app.resolve("$base/SupplierStore.kt").readText()
        assertTrue(store.contains("fun findByKey(code: String): Supplier?") && store.contains("fun remove(id: UUID)"), store)
        val useCase = app.resolve("$base/Suppliers.kt").readText()
        assertTrue(useCase.contains("status = \"Pending\","), "a server field starts at its default")
        assertTrue(useCase.contains("lastError = null,"), "an optional server field starts empty")
        assertFalse(useCase.contains("Fields.text(body, \"status\""), "a server field is never read from a body")
        assertFalse(useCase.contains("Fields.text(body, \"lastError\""), "a server field is never read from a body")
        val definition = app.resolve("modules/supply/entities/Supplier.json").readText()
        assertFalse(definition.contains("\"lastError\""), "a server field is not in the web definition")
        assertTrue(
            app
                .resolve(
                    "src/test/kotlin/com/example/tickets/MemorySupplierStore.kt",
                ).readText()
                .contains("override fun findByKey(code: String)"),
        )
        assertTrue(app.resolve("modules/supply/AGENTS.md").readText().contains("`Supplier` is a mirror of the other side (key `code`)"))
        val test = app.resolve("src/test/kotlin/com/example/tickets/SuppliersApiTest.kt").readText()
        assertTrue(test.contains("is found by its key"), "the generated test checks the key")
    }

    @Test
    fun `a mirror line is written up to the generated block's budget and left to the developer past it`() {
        eolent(app, "module", "add", "Supply", "--entity", "Supplier", "--field", "code:string:required:40", "--key", "code")
        val guide = app.resolve("modules/supply/AGENTS.md")
        val original = guide.readText()
        val line =
            "- `Warehouse` is a mirror of the other side (key `code`): a sync writes it through `WarehouseStore` " +
                "(`findByKey`, `add`, `update`, `remove`) in one unit of work; it has no create or update operation."
        val end = EntityKeys.GUIDE_END

        // Pads the block so that, with the mirror line, it is exactly the budget plus [over] bytes, end marker included.
        fun padTo(over: Int) {
            val before = original.substringBefore(end).toByteArray().size
            val x = EntityKeys.GUIDE_BUDGET + over - before - "<!--  -->\n".length - line.length - 1 - end.length
            guide.writeText(original.replace(end, "<!-- ${"x".repeat(x)} -->\n$end"))
        }

        fun addMirror() =
            eolent(
                app,
                "entity",
                "add",
                "Warehouse",
                "--module",
                "Supply",
                "--field",
                "code:string:required:40",
                "--key",
                "code",
                "--no-create",
                "--no-update",
            )

        padTo(over = 1)
        val (skipped, skippedReport) = addMirror()
        assertEquals(0, skipped, skippedReport.toString())
        assertFalse(guide.readText().contains(line), "one byte past the budget, the line is not written")
        assertTrue(skippedReport.toString().contains("would pass ${EntityKeys.GUIDE_BUDGET} bytes"), skippedReport.toString())

        padTo(over = 0)
        val (written, writtenReport) = addMirror()
        assertEquals(0, written, writtenReport.toString())
        val text = guide.readText()
        assertTrue(text.contains(line), "at the budget exactly, the line is written")
        assertEquals(EntityKeys.GUIDE_BUDGET, (text.substringBefore(end) + end).toByteArray().size)
    }

    @Test
    fun `a string key shorter than the shortest key column is refused`() {
        val (code, report) =
            eolent(app, "module", "add", "Supply", "--entity", "Supplier", "--field", "code:string:required:3", "--key", "code")

        assertEquals(1, code, report.toString())
        assertTrue(report.toString().contains("at least ${EntityKeys.MIN_KEY_LENGTH} characters"), report.toString())
    }

    @Test
    fun `a key within a parent is unique per parent`() {
        eolent(
            app,
            "module",
            "add",
            "Supply",
            "--entity",
            "Supplier",
            "--field",
            "name:string:required",
            "--field",
            "code:string:required:40",
            "--key",
            "code",
        )
        val base = "modules/supply/supply-application/src/main/kotlin/com/example/tickets/supply/application"
        val child =
            eolent(
                app,
                "entity",
                "add",
                "SupplierItem",
                "--module",
                "Supply",
                "--field",
                "name:string:required",
                "--field",
                "supplierId:guid:required:ref=Supplier",
                "--field",
                "sku:string:required:60",
                "--key",
                "sku",
                "--key-within",
                "supplierId",
            )
        assertEquals(0, child.first, child.second.toString())
        val childStore = app.resolve("$base/SupplierItemStore.kt").readText()
        assertTrue(childStore.contains("fun findByKey(supplierId: UUID, sku: String): SupplierItem?"), childStore)
        assertTrue(
            app
                .resolve("src/main/resources/db/migration/postgresql/V2__supply_supplier_item.sql")
                .readText()
                .contains("(tenant_id, supplier_id, sku)"),
        )
    }

    @Test
    fun `a unique key answers 409 with a code of the entity, declared in the manifest and written in both languages`() {
        val (code, report) =
            eolent(
                app,
                "module",
                "add",
                "Contracts",
                "--entity",
                "Contract",
                "--field",
                "contractNumber:string:required:40",
                "--key",
                "contractNumber",
                "--owned",
                "department",
            )
        assertEquals(0, code, report.toString())
        val useCase =
            app
                .resolve("modules/contracts/contracts-application/src/main/kotlin/com/example/tickets/contracts/application/Contracts.kt")
                .readText()
                .replace("\r\n", "\n")
        assertTrue(
            useCase.contains("val KEY_TAKEN = ErrorType(ErrorCode.module(\"Contracts\", \"Contracts\", \"ContractNumberTaken\"), 409)"),
            useCase,
        )
        assertTrue(useCase.contains("const val KEY_CONSTRAINT = \"ux_contracts_contract_contract_number\""), useCase)
        assertTrue(useCase.contains("fun <T> keyed(work: () -> T): T"), useCase)
        val module = app.resolve("modules/contracts/contracts-api/src/main/resources/META-INF/eolent/modules/contracts")
        val manifest = mapper.readTree(module.resolve("module.json").readText())
        assertEquals("Contracts.Contracts.ContractNumberTaken", manifest["errors"][0]["code"].asString())
        assertEquals(409, manifest["errors"][0]["status"].asInt())
        for (culture in listOf("en", "cs")) {
            val messages = mapper.readTree(module.resolve("i18n/$culture.json").readText())
            assertTrue(messages.has("Contracts.Contracts.ContractNumberTaken.Title"), "$culture title")
            assertTrue(messages.has("Contracts.Contracts.ContractNumberTaken.Detail"), "$culture detail")
        }
        assertEquals(
            "[\"i18n/en.json\",\"i18n/cs.json\"]",
            manifest["localization"]["resources"].toString(),
        )
    }

    @Test
    fun `the tests of a key on an owned entity give each row its own text and prove the 409 for a row nobody sees`() {
        eolent(
            app,
            "module",
            "add",
            "Contracts",
            "--entity",
            "Contract",
            "--field",
            "contractNumber:string:required:40",
            "--key",
            "contractNumber",
            "--owned",
            "department",
        )
        // The generated tests: each row has its own text, and the key test runs as the system for an owned entity.
        val test =
            app
                .resolve("src/test/kotlin/com/example/tickets/ContractsApiTest.kt")
                .readText()
                .replace("\r\n", "\n")
        assertTrue(test.contains("a repeated key is the same 409 for a row the caller cannot see"), test)
        assertTrue(test.contains("RecordScopes.runAsSystem { keyUnitOfWork.run { work() } }"), test)
    }

    @Test
    fun `a mirror has no 409, it keeps the raw unique violation of its store`() {
        eolent(app, "module", "add", "Contracts", "--entity", "Contract", "--field", "name:string:required")
        // A mirror (no create, no update) has no API to answer 409 on: it keeps the raw unique violation of the store.
        eolent(
            app,
            "entity",
            "add",
            "Warehouse",
            "--module",
            "Contracts",
            "--field",
            "code:string:required:40",
            "--key",
            "code",
            "--no-create",
            "--no-update",
        )
        assertFalse(
            app
                .resolve("modules/contracts/contracts-application/src/main/kotlin/com/example/tickets/contracts/application/Warehouses.kt")
                .readText()
                .contains("KEY_TAKEN"),
        )
    }

    @Test
    fun `a key whose index name would pass the 63 bytes of PostgreSQL is refused before anything is written`() {
        val (code, report) =
            eolent(
                app,
                "module",
                "add",
                "VeryLongModuleNameForTheCheck",
                "--entity",
                "VeryLongEntityNameForTheCheck",
                "--field",
                "name:string:required",
                "--field",
                "someQuiteLongKeyFieldName:string:required:40",
                "--key",
                "someQuiteLongKeyFieldName",
            )
        assertEquals(1, code, report.toString())
        assertTrue(report["error"].asString().contains("at most 63"), report.toString())
        assertFalse(app.resolve("modules/very-long-module-name-for-the-check").toFile().exists(), "nothing is written")
    }

    @Test
    fun `a key that is not the naming field gets a new value in every row the test makes, owned or not`() {
        for ((module, owned) in listOf(
            "Plain" to emptyList(),
            "Mine" to listOf("--owned", "person"),
            "Theirs" to listOf("--owned", "department"),
        )) {
            val (code, report) =
                eolent(
                    app,
                    "module",
                    "add",
                    module,
                    "--entity",
                    "${module}Account",
                    "--field",
                    "title:string:required:120",
                    "--field",
                    "accountNo:string:required:20",
                    "--key",
                    "accountNo",
                    *owned.toTypedArray(),
                )
            assertEquals(0, code, report.toString())
            val test = app.resolve("src/test/kotlin/com/example/tickets/${module}AccountsApiTest.kt").readText()
            assertTrue(test.contains("\"accountNo\" to UUID.randomUUID().toString().take(20)"), "$module: ${test.take(3000)}")
            assertFalse(test.contains("\"accountNo\" to \"a "), module)
        }
    }

    @Test
    fun `a key or server field that cannot work is refused before anything is written`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        val cases =
            listOf(
                listOf("--field", "name:string:required", "--key", "missing") to "names no field",
                listOf("--field", "name:string:required", "--field", "count:int", "--key", "count") to "must be a required",
                listOf("--field", "name:string:required", "--field", "code:string:required", "--key-within", "code") to "give --key too",
                listOf("--field", "name:string:required:server") to "at least one field a client writes",
                listOf("--field", "total:decimal:server", "--owned", "person") to "at least one field a client writes",
                listOf("--field", "name:string:required", "--field", "projectId:guid:ref=Ticket:server") to "leave out ref=",
                listOf("--field", "name:string:required", "--server", "other") to "names no field",
                listOf("--field", "name:string:required", "--field", "code:string:required:600", "--key", "code") to "at most",
            )
        for ((options, problem) in cases) {
            val (code, report) = eolent(app, *(listOf("entity", "add", "Item", "--module", "Tracker") + options).toTypedArray())
            assertEquals(1, code, report.toString())
            assertTrue(report["error"].asString().contains(problem), "$options: ${report["error"]}")
        }
        assertFalse(app.resolve("modules/tracker/entities/Item.json").exists())
    }

    @Test
    fun `a repeat skips everything, and a second module takes the next migration version`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        // The module's guides ask their author to fill them in; a repeat keeps them as edited.
        val guide = app.resolve("modules/tracker/AGENTS.md")
        guide.writeText(guide.readText().replace(Regex("\\(To write[^)]*\\)"), "Tickets of the help desk."))
        val (again, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(0, again, report.toString())
        assertEquals(setOf("skipped"), statuses(report))
        assertTrue(guide.readText().contains("Tickets of the help desk."))
        val (code, _) = eolent(app, "module", "add", "TimeTracking", "--entity", "WorkItem")
        assertEquals(0, code)
        assertTrue(app.resolve("src/main/resources/db/migration/postgresql/V2__time_tracking_work_item.sql").exists())
        val manifest =
            app
                .resolve(
                    "modules/time-tracking/time-tracking-api/src/main/resources/META-INF/eolent/modules/time-tracking/module.json",
                ).readText()
        assertTrue(manifest.contains("\"timeTrackingWorkItemsList\""))
        assertTrue(manifest.contains("\"/api/v1/work-items\""))
        assertEquals(
            2,
            app
                .resolve("build.gradle.kts")
                .readText()
                .lines()
                .count { it.contains("implementation(project(\":modules:") },
        )
    }

    @Test
    fun `a changed file stops the command before anything is written`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        val domain = app.resolve("modules/tracker/tracker-domain/build.gradle.kts")
        domain.writeText("mine")
        Files.delete(app.resolve("modules/tracker/tracker-api/build.gradle.kts"))
        val (code, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("nothing was written"))
        assertFalse(app.resolve("modules/tracker/tracker-api/build.gradle.kts").exists())
    }

    @Test
    fun `a long naming field has no index, and a decimal is read with its precision and scale`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Project")
        val (code, report) =
            eolent(app, "entity", "add", "Note", "--module", "Tracker", "--field", "body:string:required:2000", "--field", "cost:decimal")
        assertEquals(0, code, report.toString())
        val pg = app.resolve("src/main/resources/db/migration/postgresql/V2__tracker_note.sql").readText()
        assertFalse(pg.contains("ix_tracker_note_body"))
        val mysql = app.resolve("src/main/resources/db/migration/mysql/V2__tracker_note.sql").readText().replace("\r\n", "\n")
        assertTrue(mysql.contains("index ix_tracker_note_tenant (tenant_id, created_at, id)\n)"))
        assertFalse(mysql.contains("ix_tracker_note_body"))
        val service =
            app
                .resolve("modules/tracker/tracker-application/src/main/kotlin/com/example/tickets/tracker/application")
                .toFile()
                .walk()
                .filter { it.isFile }
                .joinToString("\n") { it.readText() }
        assertTrue(service.contains("Fields.decimal(body, \"cost\", 18, 4)"), service)
    }

    @Test
    fun `the test of an entity that refers makes the referred row with that entity's own precision and scale`() {
        val (module, moduleReport) =
            eolent(
                app,
                "module",
                "add",
                "Tracker",
                "--entity",
                "Project",
                "--field",
                "name:string:required",
                "--field",
                "share:decimal:required:precision=3,3",
            )
        assertEquals(0, module, moduleReport.toString())
        val (code, report) =
            eolent(
                app,
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "cost:decimal:required:precision=10,0",
                "--field",
                "projectId:guid:required:ref=Project",
            )
        assertEquals(0, code, report.toString())
        val test =
            app
                .resolve("src/test/kotlin")
                .toFile()
                .walk()
                .filter { it.isFile && it.name == "TicketsApiTest.kt" }
                .joinToString("\n") { it.readText() }
        assertTrue(test.contains(""""share" to "0.5""""), test)
        assertTrue(test.contains(""""cost" to "12""""), test)
    }

    private val ticketFields =
        arrayOf(
            "--field",
            "title:string:required:120",
            "--field",
            "estimate:int",
            "--field",
            "cost:decimal:precision=10,2",
            "--field",
            "done:bool:required",
            "--field",
            "due:date",
            "--field",
            "closedAt:datetime",
            "--field",
            "projectId:guid:ref=Project",
        )

    private fun addTicket(): Pair<Int, JsonNode> {
        eolent(app, "module", "add", "Tracker", "--entity", "Project")
        return eolent(app, "entity", "add", "Ticket", "--module", "Tracker", *ticketFields)
    }

    @Test
    fun `entity add writes a second entity's fields into every layer and the next migration`() {
        val (code, report) = addTicket()
        assertEquals(0, code, report.toString())
        val domain = app.resolve("modules/tracker/tracker-domain/src/main/kotlin/com/example/tickets/tracker/domain/Ticket.kt").readText()
        assertTrue(
            domain.contains("val title: String,") && domain.contains("val estimate: Int?,") && domain.contains("val cost: BigDecimal?,"),
        )
        assertTrue(domain.contains("const val MAX_TITLE = 120"))
        val pg = app.resolve("src/main/resources/db/migration/postgresql/V2__tracker_ticket.sql").readText()
        assertTrue(
            pg.contains("title varchar(120) not null,") && pg.contains("cost numeric(10, 2),") &&
                pg.contains("closed_at timestamp(6) with time zone,"),
        )
        assertTrue(pg.contains("create index ix_tracker_ticket_title on tracker_ticket (tenant_id, title, id);"))
        assertTrue(pg.contains("create index ix_tracker_ticket_project_id on tracker_ticket (tenant_id, project_id);"), pg)
        val mysql = app.resolve("src/main/resources/db/migration/mysql/V2__tracker_ticket.sql").readText().replace("\r\n", "\n")
        assertTrue(mysql.contains("project_id binary(16),") && mysql.contains("index ix_tracker_ticket_title (tenant_id, title, id),"))
        val store =
            app.resolve(
                "modules/tracker/tracker-infrastructure/src/main/kotlin/com/example/tickets/tracker/infrastructure/JpaTicketStore.kt",
            )
        assertTrue(store.readText().contains("fun existsProject(id: UUID): Boolean"))
    }

    @Test
    fun `entity add extends the manifest, and a repeat skips everything`() {
        addTicket()
        val manifest =
            mapper.readTree(
                app.resolve("modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json").readText(),
            )
        assertEquals(listOf("Project", "Ticket"), (0 until manifest["entities"].size()).map { manifest["entities"][it]["name"].asString() })
        assertEquals(8, manifest["operations"].size())
        val (again, repeat) = eolent(app, "entity", "add", "Ticket", "--module", "Tracker", *ticketFields)
        assertEquals(0, again, repeat.toString())
        assertEquals(setOf("skipped"), statuses(repeat))
    }

    @Test
    fun `wrong fields, a missing module and an unknown reference are refused`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Project")

        fun error(vararg args: String): String = eolent(app, *args).second["error"].asString()
        assertTrue(error("entity", "add", "Ticket", "--module", "Nowhere").contains("there is no module Nowhere"))
        assertTrue(
            error("entity", "add", "Ticket", "--module", "Tracker", "--field", "count:int:server")
                .contains("at least one field a client writes"),
        )
        assertTrue(error("entity", "add", "Ticket", "--module", "Tracker", "--field", "title:blob").contains("is not one of"))
        assertTrue(
            error(
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "n:int:20",
            ).contains("a length is for a string"),
        )
        assertTrue(
            error(
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "ownerId:guid:ref=Owner",
            ).contains("does not have"),
        )
        assertTrue(
            error(
                "entity",
                "add",
                "Ticket",
                "--module",
                "Tracker",
                "--field",
                "title:string:required",
                "--field",
                "parentId:guid:required:ref=Ticket",
            ).contains("its first row could not be made"),
        )
        assertFalse(app.resolve("modules/tracker/tracker-domain/src/main/kotlin/com/example/tickets/tracker/domain/Ticket.kt").exists())
    }

    @Test
    fun `the API test checks isolation and a missing permission where the seeds have them`() {
        assertEquals(0, eolent(app, "module", "add", "Tracker", "--entity", "Project").first)
        val test = app.resolve("src/test/kotlin/com/example/tickets/ProjectsApiTest.kt").readText()
        assertTrue(test.contains("another tenant neither reads nor changes a project"))
        assertTrue(test.contains("DevTokens.NO_ROLE_USER"))
        assertTrue(app.resolve("src/main/resources/application-dev.properties").readText().contains("eolent.tenants.seed[1].id="))
        // A create-only entity with the seeds: the isolation test's etag line once in that test, once in the first one.
        assertEquals(0, eolent(app, "entity", "add", "Memo", "--module", "Tracker", "--no-update").first)
        val memos = app.resolve("src/test/kotlin/com/example/tickets/MemosApiTest.kt").readText()
        assertEquals(2, Regex("assertNotNull\\(etag\\)").findAll(memos).count(), memos)
        assertTrue(memos.contains("another tenant neither reads nor changes a memo"))
        // The constants without the seeds in application-dev.properties are not enough either.
        val properties = app.resolve("src/main/resources/application-dev.properties")
        val seeded = properties.readText()
        properties.writeText(seeded.lines().filterNot { it.startsWith("eolent.identity.seed[2].") }.joinToString("\n"))
        assertEquals(0, eolent(app, "entity", "add", "Remark", "--module", "Tracker").first)
        // Each half is checked on its own: the isolation test stays, the one of a missing permission goes.
        val remarks = app.resolve("src/test/kotlin/com/example/tickets/RemarksApiTest.kt").readText()
        assertTrue(remarks.contains("another tenant"))
        assertFalse(remarks.contains("NO_ROLE_USER"))
        properties.writeText(seeded)
        // A principal seeded into the wrong tenant: no isolation checks either.
        properties.writeText(seeded.replace("eolent.identity.seed[2].tenant-id=", "eolent.identity.seed[2].tenant-id=x-"))
        assertEquals(0, eolent(app, "entity", "add", "Note3", "--module", "Tracker").first)
        val note3 = app.resolve("src/test/kotlin/com/example/tickets/Note3sApiTest.kt").readText()
        assertTrue(note3.contains("another tenant"))
        assertFalse(note3.contains("NO_ROLE_USER"))
        properties.writeText(seeded)
        // The second administrator is no administrator: it could not read, so the other tenant's 404 would be a 403.
        properties.writeText(seeded.replace("eolent.identity.seed[1].administrator=true", "eolent.identity.seed[1].administrator=false"))
        assertEquals(0, eolent(app, "entity", "add", "Note4", "--module", "Tracker").first)
        assertFalse(app.resolve("src/test/kotlin/com/example/tickets/Note4sApiTest.kt").readText().contains("another tenant"))
        properties.writeText(seeded)
        // The seeds are there, but not the principals the constants name (another seed in that place): no isolation checks.
        properties.writeText(seeded.replace("eolent.identity.seed[1].principal-id=", "eolent.identity.seed[1].principal-id=x-"))
        assertEquals(0, eolent(app, "entity", "add", "Note2", "--module", "Tracker").first)
        assertFalse(app.resolve("src/test/kotlin/com/example/tickets/Note2sApiTest.kt").readText().contains("another tenant"))
        properties.writeText(seeded)
        // An application made before the seeds had them: the test leaves the checks out and the report says why.
        val tokens = app.resolve("src/main/kotlin/com/example/tickets/DevTokens.kt")
        tokens.writeText(tokens.readText().replace("SECOND_TENANT", "OTHER"))
        val (code, report) = eolent(app, "entity", "add", "Ticket", "--module", "Tracker")
        assertEquals(0, code, report.toString())
        assertFalse(app.resolve("src/test/kotlin/com/example/tickets/TicketsApiTest.kt").readText().contains("another tenant"))
        assertTrue(report["next"].any { it.asString().contains("neither tenant isolation nor a missing permission") })
        // A create-only entity of that application: nothing of the isolation test is left in the class body.
        assertEquals(0, eolent(app, "entity", "add", "Note", "--module", "Tracker", "--no-update").first)
        val notes = app.resolve("src/test/kotlin/com/example/tickets/NotesApiTest.kt").readText()
        assertEquals(1, Regex("assertNotNull\\(etag\\)").findAll(notes).count(), notes)
    }

    @Test
    fun `a single application's API test checks a missing permission and no other tenant`() {
        val solo = work.resolve("Solo")
        assertEquals(0, eolent(work, "new", "Solo").first)
        assertEquals("single", mapper.readTree(solo.resolve("eolent.json").readText())["tenancy"].asString())
        val (code, report) = eolent(solo, "module", "add", "Tracker", "--entity", "Project")
        assertEquals(0, code, report.toString())
        val test = solo.resolve("src/test/kotlin/com/example/solo/ProjectsApiTest.kt").readText()
        assertTrue(test.contains("a user without the permission is refused"))
        assertTrue(test.contains("DevTokens.NO_ROLE_USER"))
        assertFalse(test.contains("another tenant"))
        assertFalse(test.contains("SECOND_TENANT"))
        assertFalse(report["next"].any { it.asString().contains("neither tenant isolation") })
        val tokens = solo.resolve("src/main/kotlin/com/example/solo/DevTokens.kt")
        tokens.writeText(tokens.readText().replace("NO_ROLE_USER", "NOBODY"))
        val (again, noRole) = eolent(solo, "entity", "add", "Memo", "--module", "Tracker")
        assertEquals(0, again, noRole.toString())
        assertFalse(solo.resolve("src/test/kotlin/com/example/solo/MemosApiTest.kt").readText().contains("a user without the permission"))
        assertTrue(noRole["next"].any { it.asString().contains("does not check a missing permission") })
    }

    @Test
    fun `outside an application, or without an entity, nothing happens`() {
        val (outside, report) = eolent(work, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(1, outside)
        assertTrue(report["error"].asString().contains("not a Kotlin application"))

        fun inProcess(vararg words: String): Int =
            CliApp(PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())).run(words.toList(), app)
        assertEquals(1, inProcess("module", "add", "Tracker"))
        assertEquals(1, inProcess("module", "add", "tracker", "--entity", "Ticket"))
        assertEquals(2, inProcess("module", "remove", "Tracker"))
        assertEquals(1, inProcess("entity", "add", "Ticket"))
    }

    @Test
    @Suppress("LongMethod")
    fun `an entity owned by a person extends PersonOwnedEntity with its filter, permissions, manifest rule and owner column`() {
        val (code, report) =
            eolent(app, "module", "add", "Tracker", "--entity", "Memo", "--field", "title:string:required:120", "--owned", "person")
        assertEquals(0, code, report.toString())
        val store =
            app
                .resolve(
                    "modules/tracker/tracker-infrastructure/src/main/kotlin/com/example/tickets/tracker/infrastructure/JpaMemoStore.kt",
                ).readText()
                .replace("\r\n", "\n")
        assertTrue(store.contains(") : PersonOwnedEntity() {"), store)
        assertTrue(store.contains("override val writeAllPermission: String get() = \"Tracker.Memos.WriteAll\""), store)
        assertTrue(
            store.contains(
                "@Filter(name = OwnedFilters.PERSON, condition = " +
                    "\"(:system = true or 'Tracker.Memos.ReadAll' in (:held) or owner_user_id = :userId)\")",
            ),
            store,
        )
        assertFalse(store.contains("TenantScopedEntity"), "the owned base class replaces it")
        assertFalse(store.contains("ownerUserId: UUID?"), "the column is the base class's, not a property of the row class")
        assertTrue(store.contains(".also { row -> row.ownerUserId = memo.ownerUserId }"), store)
        val manifest =
            mapper.readTree(
                app
                    .resolve(
                        "modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json",
                    ).readText()
                    .replace("\r\n", "\n"),
            )
        val permissions = manifest["permissions"].toList().map { it["name"].asString() }
        assertTrue("Tracker.Memos.ReadAll" in permissions && "Tracker.Memos.WriteAll" in permissions, permissions.toString())
        val rule = manifest["entities"][0]["recordAccess"]
        assertEquals("person", rule["rule"].asString())
        assertEquals("Tracker.Memos.ReadAll", rule["readAll"].asString())
        assertEquals("Tracker.Memos.WriteAll", rule["writeAll"].asString())
        assertEquals("tenantScoped", manifest["entities"][0]["tenancy"].asString())
        val postgres = app.resolve("src/main/resources/db/migration/postgresql/V1__tracker_memo.sql").readText().replace("\r\n", "\n")
        assertTrue(postgres.contains("    owner_user_id uuid,\n"), postgres)
        assertTrue(postgres.contains("create index ix_tracker_memo_owner_user_id on tracker_memo (tenant_id, owner_user_id);"), postgres)
        val mysql = app.resolve("src/main/resources/db/migration/mysql/V1__tracker_memo.sql").readText().replace("\r\n", "\n")
        assertTrue(mysql.contains("    owner_user_id binary(16),\n"), mysql)
        assertTrue(mysql.contains("index ix_tracker_memo_owner_user_id (tenant_id, owner_user_id)"), mysql)
        val useCase =
            app
                .resolve("modules/tracker/tracker-application/src/main/kotlin/com/example/tickets/tracker/application/Memos.kt")
                .readText()
                .replace("\r\n", "\n")
        assertTrue(useCase.contains("ownerUserId = RecordScopes.current?.takeUnless { scope -> scope.system }?.userId,"), useCase)
        assertFalse(useCase.contains("body, \"ownerUserId\""), "the owner is never read from a body")
        val definition = app.resolve("modules/tracker/entities/Memo.json").readText().replace("\r\n", "\n")
        assertFalse(definition.contains("ownerUserId"), "the owner is written by the module only: not in the web definition")
        val owner = mapper.readTree(definition)["owner"]
        assertEquals("person", owner["rule"].asString())
        assertEquals("ReadAll", owner["readAllPermission"].asString())
        assertEquals("WriteAll", owner["writeAllPermission"].asString())
        val api =
            app
                .resolve("modules/tracker/tracker-api/src/main/kotlin/com/example/tickets/tracker/api/MemosController.kt")
                .readText()
                .replace("\r\n", "\n")
        assertTrue(api.contains("ListFilter(\"ownerUserId\", ListFilterType.UUID)"), "Mine is a filter of the server: $api")
        assertTrue(api.contains("ownerUserIds = request.equal[\"ownerUserId\"].orEmpty().map { it as UUID },"), api)
        assertTrue(store.contains("r.ownerUserId in :ownerUserIds"), "the filter reaches the query")
        val test = app.resolve("src/test/kotlin/com/example/tickets/MemosApiTest.kt").readText().replace("\r\n", "\n")
        assertTrue(
            test.contains("a second person gets 404") && test.contains("assertFailsWith<NotFoundException>"),
            "the test proves the 404",
        )
        val guide = app.resolve("modules/tracker/AGENTS.md").readText().replace("\r\n", "\n")
        assertTrue(
            guide.contains("`Memo` is owned (person)") && guide.indexOf("`Memo` is owned") < guide.indexOf(EntityKeys.GUIDE_END),
            guide,
        )
        assertTrue(report["next"].any { it.asString().contains("Tracker.Memos.ReadAll and .WriteAll lift the owned rule") })
        val sources =
            Files.walk(app.resolve("modules")).use { files ->
                files.filter { Files.isRegularFile(it) }.map { it.readText().replace("\r\n", "\n") }.toList()
            }
        assertFalse(sources.any { "{{" in it }, "every placeholder is filled")
        // A repeat changes nothing.
        val (again, repeat) =
            eolent(app, "entity", "add", "Memo", "--module", "Tracker", "--field", "title:string:required:120", "--owned", "person")
        assertEquals(0, again, repeat.toString())
        assertEquals(setOf("skipped"), statuses(repeat))
    }

    @Test
    fun `an entity owned by a department chooses its department in the use case and asks the kernel to give a row away`() {
        val (code, report) =
            eolent(app, "module", "add", "Tracker", "--entity", "Folder", "--field", "title:string:required:120", "--owned", "department")
        assertEquals(0, code, report.toString())
        val base = "modules/tracker/tracker-infrastructure/src/main/kotlin/com/example/tickets/tracker"
        val store = app.resolve("$base/infrastructure/JpaFolderStore.kt").readText().replace("\r\n", "\n")
        assertTrue(store.contains(") : DepartmentOwnedEntity() {"), store)
        assertTrue(store.contains("department_id in (:departmentIds)"), store)
        val useCase =
            app
                .resolve(
                    "modules/tracker/tracker-application/src/main/kotlin/com/example/tickets/tracker/application/Folders.kt",
                ).readText()
                .replace("\r\n", "\n")
        assertTrue(
            useCase.contains(
                "departmentId = RecordOwnership.chooseDepartment(departments, WRITE_ALL, Fields.uuid(body, \"departmentId\")),",
            ),
            useCase,
        )
        assertTrue(
            useCase.contains("RecordOwnership.giveAway(departments, WRITE_ALL, before.departmentId, Fields.uuid(patch, \"departmentId\"))"),
        )
        assertTrue(useCase.contains("private val departments: DepartmentMembership,"))
        val manifest =
            mapper.readTree(
                app
                    .resolve(
                        "modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json",
                    ).readText()
                    .replace("\r\n", "\n"),
            )
        assertEquals("department", manifest["entities"][0]["recordAccess"]["rule"].asString())
        val definition = app.resolve("modules/tracker/entities/Folder.json").readText().replace("\r\n", "\n")
        val tree = mapper.readTree(definition)
        assertFalse(tree["fields"].any { it["name"].asString() == "departmentId" }, "the owner block replaces the plain field")
        assertEquals("department", tree["owner"]["rule"].asString())
        assertEquals("ReadAll", tree["owner"]["readAllPermission"].asString())
        assertEquals("WriteAll", tree["owner"]["writeAllPermission"].asString())
        val filter = "ListFilter(\"departmentId\", ListFilterType.UUID)"
        assertTrue(
            app
                .resolve("modules/tracker/tracker-api/src/main/kotlin/com/example/tickets/tracker/api/FoldersController.kt")
                .readText()
                .contains(filter),
        )
        assertTrue(
            app
                .resolve(
                    "src/main/resources/db/migration/postgresql/V1__tracker_folder.sql",
                ).readText()
                .replace("\r\n", "\n")
                .contains("    department_id uuid,\n"),
        )
        assertTrue(report["next"].any { it.asString().contains("PUT /api/v1/departments/{departmentId}/members/{userId}") })
    }

    @Test
    fun `owned is refused where it cannot work, before anything is written`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Project")

        fun error(vararg args: String): String {
            val (code, report) = eolent(app, "entity", "add", "Customer", "--module", "Tracker", *args)
            assertEquals(1, code, report.toString())
            return report["error"].asString()
        }
        assertTrue(error("--owned", "group").contains("--owned is person"))
        assertTrue(error("--owned", "person", "--lookup").contains("a lookup is shared by everybody"))
        assertTrue(error("--owned", "department", "--no-create").contains("no client could name the department"))
        // The owner column is added by the command: a field of that name, in any case, is the author's mistake.
        assertTrue(
            error(
                "--owned",
                "person",
                "--field",
                "name:string:required",
                "--field",
                "ownerUserId:guid",
            ).contains("adds the field ownerUserId itself"),
        )
        assertTrue(
            error(
                "--owned",
                "department",
                "--field",
                "name:string:required",
                "--field",
                "DEPARTMENTID:guid",
            ).contains("adds the field departmentId itself"),
        )
        assertTrue(
            error(
                "--owned",
                "department",
                "--field",
                "name:string:required",
                "--server",
                "departmentId",
            ).contains("cannot be a --server field"),
        )
        assertFalse(app.resolve("modules/tracker/tracker-domain/src/main/kotlin/com/example/tickets/tracker/domain/Customer.kt").exists())
    }

    @Test
    fun `long text is left out of the items of a list, and the definition says long and groups`() {
        val fields =
            listOf("title:string:required", "body:text:required", "street:string:group=Billing address", "note:text:group=billing address")
                .flatMap { listOf("--field", it) }
                .toTypedArray()
        val (code, report) = eolent(app, "module", "add", "Supply", "--entity", "Memo", *fields, "--delete")
        assertEquals(0, code, report.toString())
        val controller = controller("Memos")
        assertTrue("ListPage<MemoListItem>" in controller, controller)
        val item = controller.substringAfter("data class MemoListItem(").substringBefore("private fun Memo.listItem()")
        assertTrue("val title: String," in item && "val street: String?," in item && "val deletedAt: Instant?," in item, item)
        assertFalse("body" in item || "note" in item, item)
        val mysql = app.resolve("src/main/resources/db/migration/mysql/V1__supply_memo.sql").readText()
        assertTrue("body mediumtext not null," in mysql && "note mediumtext," in mysql, mysql)
        val definition = definition("Memo")
        assertEquals(listOf("body", "note"), definition["fields"].filter { it["long"] != null }.map { it["name"].asString() })
        assertEquals(20000, definition["fields"][1]["length"].asInt())
        assertEquals(
            """[{"name":"billingAddress","title":{"en":"Billing address"},"fields":["street","note"]}]""",
            definition["groups"].toString(),
        )
    }

    @Test
    fun `an entity whose only text is long is named by a display that is not the long text`() {
        val (code, report) = eolent(app, "module", "add", "Supply", "--entity", "Memo", "--field", "body:text:required")
        assertEquals(0, code, report.toString())
        assertEquals("id", definition("Memo")["display"].asString())
    }

    private fun module(path: String): String = app.resolve("modules/supply/$path").readText()

    private fun store(entity: String) =
        module("supply-infrastructure/src/main/kotlin/com/example/tickets/supply/infrastructure/Jpa${entity}Store.kt")

    private fun controller(plural: String) = module("supply-api/src/main/kotlin/com/example/tickets/supply/api/${plural}Controller.kt")

    private fun definition(entity: String) = mapper.readTree(module("entities/$entity.json"))

    private fun add(vararg args: String) {
        val (code, report) = eolent(app, "entity", "add", *args, "--module", "Supply")
        assertEquals(0, code, report.toString())
    }

    private fun addOrderLine() {
        val (code, report) =
            eolent(
                app,
                "module",
                "add",
                "Supply",
                "--entity",
                "OrderLine",
                "--field",
                "quantity:int:required",
                "--field",
                "price:decimal:required",
                "--field",
                "due:date",
            )
        assertEquals(0, code, report.toString())
    }

    @Test
    fun `an entity with no text field is named by its number key and else by a short id`() {
        addOrderLine()
        add("Movement", "--field", "number:int:required", "--field", "moved:decimal", "--key", "number", "--delete")
        add(
            "Allocation",
            "--field",
            "orderLineId:guid:required:ref=OrderLine",
            "--field",
            "movementId:guid:required:ref=Movement",
            "--delete",
            "--hard-delete",
        )

        // A short id: the search matches the last eight hexadecimal digits of the id from four characters on, newest first,
        // with no column and no index for the name.
        val line = store("OrderLine")
        assertTrue(line.contains("lower(right(\$idText, 8)) like :search"), line)
        assertTrue(line.contains("\"hex(r.id)\"") && line.contains("\"cast(r.id as String)\""), line)
        assertTrue(line.contains("text.length < SHORT_SEARCH"), line)
        val lineList = controller("OrderLines")
        assertTrue(lineList.contains("sortable = [\"createdAt\"], defaultSort = \"-createdAt\""), lineList)
        val migration = app.resolve("src/main/resources/db/migration/postgresql/V1__supply_order_line.sql").readText()
        assertEquals(1, Regex("create index").findAll(migration).count(), migration)
        assertEquals("id", definition("OrderLine")["display"].asString())

        // A number key names the row: searched as text, listed by it.
        assertTrue(store("Movement").contains("cast(r.number as String) like :search"), store("Movement"))
        assertTrue(
            controller("Movements").contains("sortable = [\"createdAt\", \"number\"], defaultSort = \"-createdAt\""),
            controller("Movements"),
        )
        assertEquals("number", definition("Movement")["display"].asString())

        // A guid key says nothing to a person: the short id names the row, and the key keeps its unique index.
        add("Stock", "--field", "movementId:guid:required:ref=Movement", "--field", "level:int:required", "--key", "movementId")
        assertEquals("id", definition("Stock")["display"].asString())
        assertTrue(store("Stock").contains("right(\$idText, 8)"), store("Stock"))
        assertTrue(
            app.resolve("src/main/resources/db/migration/mysql/V4__supply_stock.sql").readText().contains(
                "unique index ux_supply_stock_movement_id",
            ),
        )

        // A reference to such an entity says in the definition how its rows are named.
        val references = definition("Allocation")["references"]
        assertEquals("id", references["orderLineId"]["display"].asString())
        assertEquals("number", references["movementId"]["display"].asString())
    }

    @Test
    fun `an optional text field names a row, a server one does not, and a text field says nothing in the definition`() {
        addOrderLine()
        add("Remark", "--field", "note:string", "--field", "size:int:required")
        add("Booking", "--field", "reference:string:server", "--field", "seats:int:required")
        add("Supplier", "--field", "name:string:required")

        assertEquals(null, definition("Remark")["display"])
        val remarks = controller("Remarks")
        // An optional text is searched, but a page cannot start after a missing value: it does not sort. No list filters
        // by the text that names a row: q finds it.
        assertTrue(remarks.contains("sortable = [\"createdAt\"]") && !remarks.contains("ListFilter(\"note\")"), remarks)
        assertEquals("id", definition("Booking")["display"].asString())
        assertEquals(null, definition("Supplier")["display"])
    }

    @Test
    fun `a list sorts and filters by what was asked for, with its indexes`() {
        addOrderLine()
        add(
            "Visit",
            "--field",
            "title:string:required",
            "--field",
            "state:string:required:values=Open|Closed:default=Open",
            "--field",
            "due:date:required:sortable",
            "--field",
            "cost:decimal",
            "--field",
            "orderLineId:guid:ref=OrderLine",
            "--filterable",
            "cost",
            "--filterable",
            "due",
            "--delete",
        )

        val visits = controller("Visits")
        assertTrue(visits.contains("""sortable = ["createdAt", "title", "due"], defaultSort = "-createdAt""""), visits)
        assertTrue(visits.contains("ListFilter(\"orderLineId\", ListFilterType.UUID)"), visits)
        assertTrue(visits.contains("ListFilter(\"state\", ListFilterType.TEXT)"), visits)
        assertTrue(visits.contains("ListFilter(\"due\", ListFilterType.DATE, range = true)"), visits)
        assertTrue(visits.contains("ListFilter(\"cost\", ListFilterType.NUMBER, range = true)"), visits)
        assertFalse(visits.contains("ListFilter(\"title\""), visits)
        assertTrue(store("Visit").contains("filterBy(\"cost\", it, conditions, parameters)"), store("Visit"))
        val migration = app.resolve("src/main/resources/db/migration/postgresql/V2__supply_visit.sql").readText()
        for (index in listOf("(tenant_id, title, id)", "(tenant_id, due, id)", "(tenant_id, cost)", "(tenant_id, order_line_id)")) {
            assertTrue(migration.contains(index), migration)
        }
        // A field of few values is filtered without an index, and the sort's index serves the filter by due.
        assertFalse(migration.contains("(tenant_id, state)") || migration.contains("(tenant_id, due)"), migration)
        assertEquals(true, definition("Visit")["search"].asBoolean())
    }

    @Test
    fun `a list sorted by a field that may be empty has its empty values last`() {
        addOrderLine()
        add("Visit", "--field", "title:string:required", "--field", "code:string:20:sortable")

        val visits = controller("Visits")
        assertTrue(visits.contains("""sortable = ["createdAt", "title", "code"]"""), visits)
        val store = store("Visit")
        assertTrue(store.contains("nulls last"), store)
        assertTrue(store.contains("""private val EMPTY_LAST = setOf("code")"""), store)
    }

    @Test
    fun `a field that cannot be sorted or filtered by is refused`() {
        addOrderLine()
        for (
        (field, why) in
        listOf(
            "body:text:required:sortable" to "long text",
            "body:text:filterable" to "long text",
            "note:string:501:filterable" to "into an index",
            "done:bool:required:sortable" to "no order",
        )
        ) {
            val (code, report) = eolent(app, "entity", "add", "Refused", "--module", "Supply", "--field", field)
            assertTrue(code != 0 && report["error"].asString().contains(why), report.toString())
        }
        val (code, report) = eolent(app, "entity", "add", "Refused", "--module", "Supply", "--sortable", "missing")
        assertTrue(code != 0 && report["error"].asString().contains("names no field"), report.toString())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
    }
}
