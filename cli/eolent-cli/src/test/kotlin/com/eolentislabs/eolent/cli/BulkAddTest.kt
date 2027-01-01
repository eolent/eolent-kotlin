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

/** `bulk add` and `entity add --bulk`: the controller, the test, the manifest, the definition, and what is refused. */
class BulkAddTest {
    private val app = Files.createTempDirectory("eolent-bulk-test")
    private val mapper = JsonMapper.builder().build()
    private val runner = ToolRunner { _, _ -> error("nothing runs without --ui") }

    // A web package that reads "bulk" in a definition, whatever this build pins.
    private var web = mapOf("EOLENT_WEB_PACKAGE" to "file:web.tgz")

    init {
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        app.resolve("settings.gradle.kts").writeText("$anchor their includes below this line).\n")
        app.resolve("build.gradle.kts").writeText("    implementation(libs.eolent.audit)\n$anchor one line per module below this one).\n")
    }

    @AfterTest
    fun clean() {
        app.toFile().deleteRecursively()
    }

    private fun eolent(vararg args: String): Pair<Int, JsonNode> {
        val out = ByteArrayOutputStream()
        val cli = CliApp(PrintStream(out), PrintStream(ByteArrayOutputStream()), runner, webEnvironment = web)
        val code = cli.run(args.toList() + "--json", app)
        return code to mapper.readTree(out.toString())
    }

    private fun ok(vararg args: String): JsonNode {
        val (code, report) = eolent(*args)
        assertEquals(0, code, report.toString())
        return report
    }

    private fun file(path: String) = app.resolve("modules/sales/$path")

    private fun controller(entity: String) = file("sales-api/src/main/kotlin/com/example/tickets/sales/api/${entity}BulkController.kt")

    private val manifest get() = mapper.readTree(file("sales-api/src/main/resources/META-INF/eolent/modules/sales/module.json").readText())

    private fun definition(entity: String) = mapper.readTree(file("entities/$entity.json").readText())

    private fun module() = ok("module", "add", "Sales", "--entity", "Product", "--field", "name:string:required", "--delete")

    private fun item(
        entity: String,
        vararg more: String,
    ) = eolent("entity", "add", entity, "--module", "Sales", *more)

    private fun store(entity: String) =
        file("sales-infrastructure/src/main/kotlin/com/example/tickets/sales/infrastructure/Jpa${entity}Store.kt")

    private fun operations(entity: String) =
        manifest["operations"]
            .filter { it["entity"].asString() == entity }
            .map { it["operationId"].asString() }
            .filter { it.endsWith("Many") }

    @Test
    fun `bulk add writes the three operations of a soft-deletable entity, the test, the manifest and the definition, once`() {
        module()
        ok("bulk", "add", "Sales", "Product")

        val code = controller("Product").readText()
        assertTrue(code.contains("\"salesProductsDeleteMany\""), code)
        assertTrue(code.contains("alsoRequires = [\"Sales.Products.Restore\"]"), code)
        assertTrue(code.contains("BulkProperty(\"name\")"), code)
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/ProductBulkTest.kt").exists())
        assertTrue(manifest["entities"].single { it["name"].asString() == "Product" }["bulk"].asBoolean())
        assertTrue(manifest["permissions"].any { it["name"].asString() == "Sales.Products.DeleteMany" })
        assertTrue(manifest["permissions"].any { it["name"].asString() == "Sales.Products.ChangeMany" })
        assertEquals(listOf("salesProductsDeleteMany", "salesProductsChangeMany", "salesProductsRestoreMany"), operations("Product"))
        assertEquals(listOf("name"), definition("Product")["bulk"]["change"].values().map { it.asString() })

        val repeat = ok("bulk", "add", "Sales", "Product")
        assertEquals(setOf("skipped"), repeat["steps"].values().map { it["status"].asString() }.toSet())
    }

    @Test
    fun `entity add with bulk leaves out the unique key and secrets, and a repeat without it keeps it`() {
        module()
        val arguments = arrayOf("--field", "code:string:required", "--field", "label:string", "--field", "token:secret", "--key", "code")
        assertEquals(0, item("Item", *arguments, "--delete", "--hard-delete", "--bulk").first)

        val code = controller("Item").readText()
        assertFalse(code.contains("BulkProperty(\"code\")"), code)
        assertFalse(code.contains("BulkProperty(\"token\")"), code)
        assertFalse(code.contains("restoreMany"), code)
        assertEquals(listOf("salesItemsDeleteMany", "salesItemsChangeMany"), operations("Item"))

        assertEquals(0, item("Item", *arguments, "--delete", "--hard-delete").first)
        assertEquals(listOf("label"), definition("Item")["bulk"]["change"].values().map { it.asString() })
    }

    @Test
    fun `a soft-deletable row moves its version, also one written before rows did`() {
        module()
        assertTrue(store("Product").readText().contains("VersionedRecord"))
        val old =
            store("Product")
                .readText()
                .replace("\r\n", "\n")
                .replace("import com.eolentislabs.eolent.kernel.persistence.VersionedRecord\n", "")
                .replace(Regex("(?s),\\n    VersionedRecord \\{.*?\\n    }\\n\\n"), " {\n")
        assertFalse(old.contains("recordVersion"), old)
        store("Product").writeText(old)

        ok("bulk", "add", "Sales", "Product")
        assertTrue(store("Product").readText().contains("override fun newRecordVersion()"))
    }

    @Test
    fun `an entity with nothing to do for many, and lines, are refused before anything is written`() {
        module()
        assertEquals(0, item("Fixed", "--no-update").first)
        val (code, report) = eolent("bulk", "add", "Sales", "Fixed")
        assertEquals(1, code, report.toString())
        assertTrue(report["error"].asString().contains("neither a delete nor an update"), report.toString())
        assertFalse(controller("Fixed").exists())

        assertEquals(1, item("Other", "--no-update", "--bulk").first)
        assertFalse(controller("Other").exists())

        assertEquals(0, item("ProductLine", "--lines-of", "Product").first)
        val (lines, refusal) = eolent("bulk", "add", "Sales", "ProductLine")
        assertEquals(1, lines, refusal.toString())
        assertTrue(refusal["error"].asString().contains("through their record"), refusal.toString())
        assertEquals(1, item("Line", "--lines-of", "Product", "--bulk").first)
    }

    @Test
    fun `screens that cannot choose rows get a definition without bulk, and are told so`() {
        web = emptyMap()
        module()
        val report = ok("bulk", "add", "Sales", "Product")
        val tool = WebTool(runner, web)
        assertTrue(tool.bulkProblem("0.2.0-alpha.20") != null)
        assertTrue(tool.bulkProblem("0.2.0-alpha.21") == null)
        // With the @eolent/web this build pins: the definition says bulk when its screens can choose rows, else the report says why.
        val problem = tool.bulkProblem()
        assertEquals(problem == null, definition("Product").has("bulk"))
        assertEquals(problem != null, report["next"].values().any { "0.2.0-alpha.21" in it.asString() }, report.toString())
    }
}
