package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The import of an entity: `entity add`, `module add` and `import add` (hub spec/import.md). */
class ImportTest {
    private val app = Files.createTempDirectory("eolent-import-test")
    private val mapper = JsonMapper.builder().build()
    private val runner = ToolRunner { _, _ -> error("nothing runs without --ui") }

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
        val code = CliApp(PrintStream(out), PrintStream(ByteArrayOutputStream()), runner).run(args.toList() + "--json", app)
        return code to mapper.readTree(out.toString())
    }

    private fun ok(vararg args: String): JsonNode {
        val (code, report) = eolent(*args)
        assertEquals(0, code, report.toString())
        return report
    }

    private fun path(path: String) = app.resolve("modules/buying/$path")

    private fun source(
        layer: String,
        name: String,
    ) = path("buying-$layer/src/main/kotlin/com/example/tickets/buying/$layer/$name.kt")

    private val manifestFile get() = path("buying-api/src/main/resources/META-INF/eolent/modules/buying/module.json")
    private val manifest get() = mapper.readTree(manifestFile.readText())

    private fun definition(entity: String) = mapper.readTree(path("entities/$entity.json").readText())

    private fun vendors(vararg more: String) = ok("module", "add", "Buying", "--entity", "Vendor", *more)

    private fun add(
        entity: String,
        vararg more: String,
    ) = ok("entity", "add", entity, "--module", "Buying", *more)

    private fun snapshot(): Map<String, String> =
        app
            .toFile()
            .walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(app.toFile()).path to it.readText() }

    private fun hasImport(entity: String) = source("api", "${entity}Import").exists()

    @Test
    fun `a row names the department of a record that a department owns, also with import add`() {
        vendors()
        add("Claim", "--field", "subject:string:required", "--owned", "department", "--import")
        add("Ticket", "--field", "subject:string:required", "--owned", "department")
        val added = ok("import", "add", "Buying", "--entity", "Ticket")
        for (entity in listOf("Claim", "Ticket")) {
            val code = source("api", "${entity}Import").readText()
            assertTrue("ImportReferences.department(\n                        \"Buying.${entity}s.WriteAll\"," in code, code)
            assertTrue("departments: ObjectProvider<DepartmentNames>," in code, code)
            val test = app.resolve("src/test/kotlin/com/example/tickets/${entity}sImportTest.kt").readText()
            assertTrue("\"department\" to namedDepartment()" in test, test)
            assertFalse("\"departmentId\" to" in test.substringAfter("private fun row()").substringBefore("\n"), test)
        }
        assertTrue(added["next"].any { "by \"department\": its name" in it.asString() }, added.toString())
    }

    @Test
    fun `an entity with a field department of its own keeps departmentId in a row, and is told so`() {
        vendors()
        val report = add("Claim", "--field", "department:string", "--owned", "department", "--import")
        val code = source("api", "ClaimImport").readText()
        assertFalse("ImportReferences" in code, code)
        assertTrue(report["next"].any { "has a field department of its own" in it.asString() }, report.toString())
    }

    @Test
    fun `--import writes the operation, the permission, the manifest, the definition and a test`() {
        vendors()
        add(
            "Order",
            "--field",
            "number:int:required",
            "--key",
            "number",
            "--field",
            "vendorId:guid:required:ref=Vendor",
            "--field",
            "apiToken:secret",
            "--import",
        )
        val api = source("api", "OrderImport").readText()
        assertTrue("@PostMapping(\"/api/v1/orders/actions/import\")" in api, api)
        assertTrue("\"buyingOrdersImport\"" in api && "alsoRequires = [\"Buying.Orders.Create\"]" in api, api)
        assertTrue("properties = setOf(\"number\", \"vendorId\", \"apiToken\")" in api, api)
        assertTrue("secretProperties = setOf(\"apiToken\")" in api && "property = \"number\"" in api, api)
        assertTrue("queries.namedVendor(names)" in api, api)
        val queries = source("infrastructure", "OrderImportQueries").readText()
        assertTrue("select r.name, r.id from VendorRow r where lower(trim(r.name)) in :names" in queries, queries)
        val permission = manifest["permissions"].single { it["name"].asString() == "Buying.Orders.Import" }
        assertEquals("Import Orders", permission["displayName"].asString())
        assertEquals("Buying.Orders", permission["parent"].asString())
        val operation = manifest["operations"].single { it["operationId"].asString() == "buyingOrdersImport" }
        assertEquals("Buying.Orders.Import", operation["permission"].asString())
        assertTrue(manifest["entities"].single { it["name"].asString() == "Order" }["import"].asBoolean())
        assertTrue(definition("Order")["import"].asBoolean())
        assertEquals("number", definition("Order")["importKey"].asString())
        val test = app.resolve("src/test/kotlin/com/example/tickets/OrdersImportTest.kt").readText()
        assertTrue("a row whose key a record has is skipped" in test && "namedVendor().uppercase()" in test, test)
        assertFalse(hasImport("Vendor"), "not asked for, and no screens")
    }

    @Test
    fun `without a word there is no import without screens, and the two flags together are refused`() {
        vendors("--import")
        assertTrue(hasImport("Vendor"))
        add("Plain")
        add("Other", "--no-import")
        assertFalse(hasImport("Plain") || hasImport("Other"))
        val before = snapshot()
        val (code, report) = eolent("entity", "add", "Both", "--module", "Buying", "--import", "--no-import")
        assertEquals(1, code)
        assertTrue("not both" in report["error"].asString(), report.toString())
        assertEquals(before, snapshot())
    }

    @Test
    fun `--import is refused with a reason where it cannot be done, and nothing is written`() {
        vendors()
        val before = snapshot()
        for ((more, reason) in listOf(
            listOf("--no-create") to "has no create operation",
            listOf("--field", "password:secret:required", "--field", "name:string") to "a secret is never imported",
        )) {
            val (code, report) = eolent("entity", "add", "Thing", "--module", "Buying", "--import", *more.toTypedArray())
            assertEquals(1, code, report.toString())
            assertTrue(reason in report["error"].asString(), report.toString())
            assertEquals(before, snapshot())
        }
    }

    @Test
    fun `import add gives an entity that exists what entity add --import writes, and a repeat changes nothing`() {
        vendors()
        add("Grade", "--lookup", "--row", "Low")
        add("Later", "--field", "name:string:required", "--field", "gradeId:guid:ref=Grade", "--field", "parentId:guid:ref=Later")
        val dry = ok("import", "add", "Buying", "--entity", "Later", "--dry-run")
        assertTrue(dry["steps"].any { it["status"].asString() == "planned" })
        assertFalse(hasImport("Later"))
        val report = ok("import", "add", "Buying", "--entity", "Later")
        val api = source("api", "LaterImport").readText()
        assertTrue("selfReference = true" in api, api)
        val queries = source("infrastructure", "LaterImportQueries").readText()
        assertTrue("lower(trim(r.code)) in :names or lower(trim(r.name)) in :names" in queries, queries)
        assertTrue(report["next"].any { "names the Grade of gradeId by \"grade\": its code or name" in it.asString() })
        assertTrue(definition("Later")["import"].asBoolean())
        val after = snapshot()
        ok("import", "add", "Buying", "--entity", "Later")
        add("Later", "--field", "name:string:required", "--field", "gradeId:guid:ref=Grade", "--field", "parentId:guid:ref=Later")
        assertEquals(after, snapshot())
    }

    @Test
    fun `an entity from before gets validateCreate, and code changed by hand is named with nothing written`() {
        vendors()
        val useCases = source("application", "Vendors")
        val written = useCases.readText()
        val method = written.substring(written.indexOf("    /** Checks a create request"), written.indexOf("    private fun newRow"))
        useCases.writeText(written.replace(method, ""))
        ok("import", "add", "Buying", "--entity", "Vendor")
        assertEquals(written, useCases.readText())

        // The same with Windows line ends, which the file keeps.
        val windows = written.replace("\r\n", "\n").replace("\n", "\r\n")
        useCases.writeText(windows.replace(method.replace("\r\n", "\n").replace("\n", "\r\n"), ""))
        Files.delete(source("api", "VendorImport"))
        manifestFile.writeText(manifestFile.readText().replace(Regex(""""import"\s*:\s*true"""), "\"import\": false"))
        ok("import", "add", "Buying", "--entity", "Vendor")
        assertEquals(windows, useCases.readText())

        add("Later")
        val changed = source("application", "Laters")
        changed.writeText(changed.readText().replace("validateCreate", "check").replace("newRow", "build"))
        val before = snapshot()
        val (code, report) = eolent("import", "add", "Buying", "--entity", "Later")
        assertEquals(1, code, report.toString())
        assertTrue("validateCreate" in report["error"].asString(), report.toString())
        assertEquals(before, snapshot())
    }

    @Test
    fun `import add refuses an unknown entity and a wrong command line`() {
        vendors()
        val (code, report) = eolent("import", "add", "Buying", "--entity", "Nothing")
        assertEquals(1, code)
        assertTrue("has no entity Nothing" in report["error"].asString(), report.toString())
        val (usage, wrong) = eolent("import", "add", "--entity", "Vendor")
        assertEquals(1, usage)
        assertTrue("eolent import add <Module> --entity <Entity>" in wrong["error"].asString(), wrong.toString())
    }

    @Test
    fun `attachments added after an import are kept by a repeat of entity add`() {
        vendors("--import")
        ok("attachments", "add", "Buying", "Vendor")
        val after = definition("Vendor")
        assertTrue(after["import"].asBoolean() && after["attachments"].asBoolean())
        ok("entity", "add", "Vendor", "--module", "Buying", "--attachments")
        assertEquals(after, definition("Vendor"))
        ok("entity", "add", "Vendor", "--module", "Buying")
        assertEquals(after, definition("Vendor"))
    }

    @Test
    fun `an import that the manifest declares and the generated file does not hold is left alone and said`() {
        vendors("--import")
        source("api", "VendorImport").toFile().delete()
        val before = snapshot()
        val report = ok("import", "add", "Buying", "--entity", "Vendor").toString()
        assertTrue("the manifest says that Vendor has an import" in report && "VendorImport.kt" in report, report)
        assertEquals(before, snapshot())
    }

    @Test
    fun `an entity whose code would not build is refused and nothing is written`() {
        vendors()
        val before = snapshot()
        val names =
            listOf(
                "Object" to emptyList(),
                "String" to emptyList(),
                "Entry" to listOf("--plural", "When"),
                "Moment" to listOf("--plural", "Instant"),
            )
        for ((name, more) in names) {
            val (code, report) = eolent("entity", "add", name, "--module", "Buying", *more.toTypedArray())
            assertEquals(1, code, report.toString())
            assertTrue("would not build" in report["error"].asString(), report.toString())
        }
        assertEquals(1, eolent("entity", "add", "Field", "--module", "Buying").first)
        assertEquals(before, snapshot())
    }
}
