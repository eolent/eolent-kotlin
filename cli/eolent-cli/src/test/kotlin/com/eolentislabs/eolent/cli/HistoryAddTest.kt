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

/** `history add` and `entity add --history`: the controller, the test, the manifest, and what is refused. */
class HistoryAddTest {
    private val app = Files.createTempDirectory("eolent-history-test")
    private val mapper = JsonMapper.builder().build()
    private val runner = ToolRunner { _, _ -> error("nothing runs without --ui") }

    // A web package that reads "history" in a definition, whatever this build pins.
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

    private fun controller(entity: String) = file("sales-api/src/main/kotlin/com/example/tickets/sales/api/${entity}HistoryController.kt")

    private val manifest get() = mapper.readTree(file("sales-api/src/main/resources/META-INF/eolent/modules/sales/module.json").readText())

    private fun definition(entity: String) = mapper.readTree(file("entities/$entity.json").readText())

    private fun module() = ok("module", "add", "Sales", "--entity", "Product", "--field", "name:string:required", "--delete")

    private fun order(vararg more: String) =
        ok(
            "entity",
            "add",
            "Order",
            "--module",
            "Sales",
            "--field",
            "title:string:required",
            "--field",
            "productId:guid:ref=Product",
            *more,
        )

    @Test
    fun `history add writes the controller with the names of linked records, the test and the manifest, once`() {
        module()
        order()
        ok("history", "add", "Sales", "Order")

        val code = controller("Order").readText()
        assertTrue(code.contains("@EolentOperation(\"salesOrdersHistory\", alsoRequires = [\"Sales.Orders.Read\"])"), code)
        // A soft-deleted product is named only for a person who may restore it.
        assertTrue(code.contains("restorePermission = \"Sales.Products.Restore\""), code)
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/OrderHistoryTest.kt").exists())
        val order = manifest["entities"].single { it["name"].asString() == "Order" }
        assertTrue(order["history"].asBoolean())
        assertTrue(manifest["permissions"].any { it["name"].asString() == "Sales.Orders.ReadHistory" })
        assertTrue(manifest["dependencies"].any { it["name"].asString() == "audit" })
        assertEquals(
            "/api/v1/orders/{orderId}/history",
            manifest["operations"].single { it["operationId"].asString() == "salesOrdersHistory" }["path"].asString(),
        )
        assertTrue(definition("Order")["history"].asBoolean())

        val repeat = ok("history", "add", "Sales", "Order")
        assertEquals(setOf("skipped"), repeat["steps"].values().map { it["status"].asString() }.toSet())
    }

    @Test
    fun `entity add with history writes the same, and a repeat without it keeps it`() {
        module()
        order("--history")
        assertTrue(controller("Order").exists())
        assertTrue(definition("Order")["history"].asBoolean())

        order()
        assertTrue(definition("Order")["history"].asBoolean())
        assertTrue(manifest["entities"].single { it["name"].asString() == "Order" }["history"].asBoolean())
    }

    @Test
    fun `lines added later give the history the names of what they refer to`() {
        module()
        order("--history")
        ok(
            "entity",
            "add",
            "OrderLine",
            "--module",
            "Sales",
            "--lines-of",
            "Order",
            "--field",
            "partId:guid:ref=Product",
        )
        val code = controller("Order").readText()
        assertTrue(code.contains("entity = \"OrderLine\""), code)

        val (lines, report) = eolent("history", "add", "Sales", "OrderLine")
        assertEquals(1, lines, report.toString())
        assertTrue(report["error"].asString().contains("history of its record"), report.toString())
    }

    @Test
    fun `screens that cannot show a history get a definition without it, and are told so`() {
        web = emptyMap()
        module()
        order()
        val report = ok("history", "add", "Sales", "Order")
        if (WebTool(runner, web).historyProblem() != null) {
            assertFalse(definition("Order").has("history"))
            assertTrue(report["next"].values().any { "0.2.0-alpha.21" in it.asString() }, report.toString())
        }
    }

    @Test
    fun `an application without the audit module is refused before anything is written`() {
        module()
        order()
        app.resolve("build.gradle.kts").writeText("// no audit\n")
        val (code, report) = eolent("history", "add", "Sales", "Order")
        assertEquals(1, code, report.toString())
        assertFalse(controller("Order").exists())
        val (added, _) = eolent("entity", "add", "Invoice", "--module", "Sales", "--history")
        assertEquals(1, added)
    }
}
