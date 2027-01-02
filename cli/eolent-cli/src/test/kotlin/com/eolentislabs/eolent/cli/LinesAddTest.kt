package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private const val CATALOG = """
[libraries]
eolent-kernel = { module = "com.eolentislabs.eolent:eolent-kernel", version.ref = "eolent" }

[plugins]
"""

private const val OLD = """
{ "formatVersion": 1, "module": "Sales", "database": "postgresql", "schema": "public",
  "entities": [
    { "name": "Order", "plural": "Orders", "root": "orders" },
    { "name": "OrderLine", "plural": "OrderLines", "root": "order_line" }
  ],
  "tables": [
    { "table": "orders", "decision": "import", "key": { "column": "id" }, "columns": [
        { "column": "id", "use": "key" },
        { "column": "title", "property": "Title" } ] },
    { "table": "order_line", "decision": "import", "key": { "column": "id" }, "columns": [
        { "column": "id", "use": "key" },
        { "column": "order_id", "use": "reference", "property": "OrderId", "references": { "table": "orders" } },
        { "column": "quantity", "property": "Quantity" },
        { "column": "unit_price", "property": "UnitPrice" } ] }
  ] }
"""

/** `entity add --lines-of`: the files of the lines, the edits of the record's own files, and what is refused. */
class LinesAddTest {
    private val app = Files.createTempDirectory("eolent-lines-test")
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

    private fun file(path: String) = app.resolve("modules/sales/$path")

    private fun source(
        layer: String,
        name: String,
    ) = file("sales-$layer/src/main/kotlin/com/example/tickets/sales/$layer/$name")

    private val manifest get() = mapper.readTree(file("sales-api/src/main/resources/META-INF/eolent/modules/sales/module.json").readText())

    private fun order(vararg more: String) {
        val (code, report) =
            eolent("module", "add", "Sales", "--entity", "Order", "--field", "title:string:required", "--delete", *more)
        assertEquals(0, code, report.toString())
    }

    private fun lines(vararg more: String) =
        eolent(
            "entity",
            "add",
            "OrderLine",
            "--module",
            "Sales",
            "--lines-of",
            "Order",
            "--field",
            "quantity:int:required",
            "--field",
            "unitPrice:decimal:required",
            *more,
        )

    @Test
    fun `lines with a total write their files and give the record the sum`() {
        order()
        val (code, report) = lines("--total", "total=quantity*unitPrice")
        assertEquals(0, code, report.toString())

        listOf(
            "domain" to "OrderLine.kt",
            "domain" to "OrderTotals.kt",
            "application" to "OrderLines.kt",
            "application" to "OrderLineStore.kt",
            "infrastructure" to "JpaOrderLineStore.kt",
            "api" to "OrderLinesController.kt",
            "api" to "OrderLineConfiguration.kt",
        ).forEach { (layer, name) -> assertTrue(source(layer, name).exists(), name) }
        assertTrue(source("domain", "Order.kt").readText().contains("val total: BigDecimal = BigDecimal.ZERO,"))
        val row = source("infrastructure", "JpaOrderStore.kt").readText()
        assertTrue(row.contains("RecordWithLines") && row.contains("override fun linesChanged()"), row)
        val controller = source("api", "OrdersController.kt").readText()
        assertTrue(controller.contains("): OrderDocument {") && controller.contains("orderLines.create(body, sent, errors)"), controller)
        val entity = manifest["entities"].toList().single { it["name"].asString() == "OrderLine" }
        assertEquals("Sales.Order", entity["linesOf"].asString())
        val operations = manifest["operations"].toList().associate { it["operationId"].asString() to it["permission"].asString() }
        assertEquals("Sales.Orders.Read", operations["salesOrdersPreview"])
        assertEquals("Sales.Orders.Read", operations["salesOrderLinesList"])
        val migration = app.resolve("src/main/resources/db/migration/postgresql/V2__sales_order_line.sql").readText()
        assertTrue(migration.contains("alter table sales_order add column total numeric(19, 4)"), migration)

        val definition = mapper.readTree(file("entities/Order.json").readText())["lines"]
        assertEquals("OrderLine", definition["entity"].asString())
        assertEquals("orderId", definition["parentProperty"].asString())
        assertEquals("salesOrderLines", definition["operationPrefix"].asString())
        assertEquals("order-lines", definition["apiPath"].asString())
        assertEquals("amount", definition["computed"][0]["name"].asString())
        assertEquals("total", definition["totals"][0]["name"].asString())
    }

    @Test
    fun `a field that names an add-on's record is a plain guid that the definition names`() {
        order("--field", "companyId:guid:required:ref=Parties.Company")
        val (code, report) = lines("--field", "productId:guid:ref=Invoicing.Product")
        assertEquals(0, code, report.toString())

        val definition = mapper.readTree(file("entities/Order.json").readText())
        assertEquals("Company", definition["references"]["companyId"]["entity"].asString())
        assertEquals("Parties", definition["references"]["companyId"]["module"].asString())
        val product = definition["lines"]["references"]["productId"]
        assertEquals("Invoicing.Catalog.Read", product["readPermission"].asString())
        assertFalse(product["page"].asBoolean())
        assertTrue(product["whole"].asBoolean())
        assertFalse(source("application", "OrderLines.kt").readText().contains("existsProduct"))
    }

    @Test
    fun `a reference to an add-on that cannot work is refused`() {
        order()
        listOf(
            "productId:guid:ref=Invoicing.Nothing",
            "productId:string:ref=Invoicing.Product",
            "productId:guid:server:ref=Invoicing.Product",
        ).forEach { assertTrue(lines("--field", it).first != 0, it) }
        assertFalse(source("domain", "OrderLine.kt").exists())
    }

    @Test
    fun `the same command again changes nothing`() {
        order()
        assertEquals(0, lines().first)
        val before = source("api", "OrdersController.kt").readText()
        val (code, report) = lines()
        assertEquals(0, code, report.toString())
        assertTrue(report["steps"].toList().all { it["status"].asString() == "skipped" }, report.toString())
        assertEquals(before, source("api", "OrdersController.kt").readText())
        assertFalse(source("domain", "OrderTotals.kt").exists(), "no total")
        assertFalse(source("domain", "Order.kt").readText().contains("total"))
    }

    @Test
    fun `lines have a loading operation, and a repeat adds it to lines that have none`() {
        order()
        assertEquals(0, lines("--total", "total=quantity*unitPrice").first)
        val loading = source("application", "OrderLineLoading.kt")
        val configuration = source("api", "OrderLineLoadingConfiguration.kt")
        val written = loading.readText()
        listOf("data class OrderLineLoad(", "// ref Order", "val orderId: UUID,", "val position: Int?,").forEach {
            assertTrue(written.contains(it), written)
        }
        assertTrue(written.contains("OrderTotals.of("), written)

        // As an earlier release left them, with a file that was changed by hand since.
        Files.delete(loading)
        Files.delete(configuration)
        val useCases = source("application", "OrderLines.kt")
        useCases.writeText(useCases.readText() + "// by hand\n")
        val (code, report) = lines("--total", "total=quantity*unitPrice")

        assertEquals(0, code, report.toString())
        assertEquals(written, loading.readText())
        assertTrue(configuration.exists())
        assertTrue(useCases.readText().endsWith("// by hand\n"))
    }

    @Test
    fun `load add writes the load of the lines`() {
        app.resolve("gradle").createDirectories()
        app.resolve("gradle/libs.versions.toml").writeText(CATALOG)
        app.resolve(".gitignore").writeText("build/\n")
        order()
        assertEquals(0, lines("--total", "total=quantity*unitPrice").first)
        app.resolve("import").createDirectories()
        app.resolve("import/Sales.import.json").writeText(OLD)

        val (code, report) = eolent("load", "add")

        assertEquals(0, code, report.toString())
        val writers =
            Files.walk(app.resolve("loader")).use { paths ->
                paths
                    .filter { it.fileName.toString() == "LoadWriters.kt" }
                    .toList()
                    .single()
                    .readText()
            }
        assertTrue(writers.contains("LoadWriter<com.example.tickets.sales.application.OrderLineLoad>"), writers)
        assertTrue(writers.contains("create = { request, _ -> useCase.create(request) }"), writers)
        assertTrue(writers.contains("update = { request, record -> useCase.update(record.id, request) }"), writers)
        val mapping = app.resolve("load/mapping.json").readText()
        assertTrue(mapping.contains("Sales.OrderLine") && mapping.contains("\"orderId\""), mapping)
        val gaps = app.resolve("load/gaps.md").readText()
        assertTrue(gaps.contains("Sales.Order.total is computed from the lines (Sales.OrderLine)"), gaps)

        Files.delete(source("application", "OrderLineLoading.kt"))
        val (_, without) = eolent("load", "add")
        assertTrue(without.toString().contains("--lines-of Order"), without.toString())
    }

    @Test
    fun `an action of the record added before the lines answers with them`() {
        order()
        assertEquals(0, eolent("action", "add", "Sales", "Order", "Approve").first)
        assertEquals(0, lines().first)
        assertEquals(0, eolent("action", "add", "Sales", "Order", "Close").first)
        listOf("OrderApproveActionController.kt", "OrderCloseActionController.kt").forEach { name ->
            val text = source("api", name).readText()
            assertTrue(text.contains("): OrderDocument {"), text)
            assertTrue(Regex("""\.document\((lines|orderLines)\.of\(answer\.id\)\)""").containsMatchIn(text), text)
        }
    }

    @Test
    fun `what does not fit lines is refused and nothing is written`() {
        order()
        val refused =
            mapOf(
                listOf("--delete") to "a line is removed",
                listOf("--owned", "person") to "owned as its record is",
                listOf("--field", "token:secret") to "lines have none",
                listOf("--field", "note:text") to "long text",
                listOf("--field", "attributes:json") to "a JSON field",
                listOf("--field", "position:int") to "has already",
                listOf("--total", "total=quantity*missing") to "required int, long or decimal",
                listOf("--total", "version=quantity*unitPrice") to "has for something else",
            )
        refused.forEach { (words, expected) ->
            val (code, report) = lines(*words.toTypedArray())
            assertEquals(1, code, report.toString())
            assertTrue(report["error"].asString().contains(expected), "$words: ${report["error"]}")
        }
        assertFalse(source("domain", "OrderLine.kt").exists())
    }

    @Test
    fun `a record that cannot take lines is refused`() {
        order("--no-update")
        assertTrue(lines().second["error"].asString().contains("no create or no update"))
        assertEquals(0, eolent("entity", "add", "Plain", "--module", "Sales").first)
        val (code, report) = eolent("entity", "add", "Item", "--module", "Sales", "--lines-of", "Missing")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("has no entity Missing"), report.toString())
        val (_, alone) = eolent("entity", "add", "Item", "--module", "Sales", "--total", "a=b*c")
        assertTrue(alone["error"].asString().contains("--lines-of"), alone.toString())
    }

    @Test
    fun `a record with lines has one kind of them, and no conversion to soft delete`() {
        val (added, report) = eolent("module", "add", "Sales", "--entity", "Order", "--delete", "--hard-delete")
        assertEquals(0, added, report.toString())
        assertEquals(0, lines().first)
        val (second, again) = eolent("entity", "add", "Note", "--module", "Sales", "--lines-of", "Order")
        assertEquals(1, second)
        assertTrue(again["error"].asString().contains("has lines already"), again.toString())
        val (converted, soft) = eolent("entity", "soft-delete", "Sales", "Order")
        assertEquals(1, converted)
        assertTrue(soft["error"].asString().contains("has lines"), soft.toString())
    }

    @Test
    fun `a record changed by hand stops before anything is written`() {
        order()
        val useCases = source("application", "Orders.kt")
        useCases.writeText(useCases.readText().replace("store.add(created)", "store.add(created) // mine"))
        val (code, report) = lines()
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("Orders.kt is not as eolent entity add writes it"), report.toString())
        assertFalse(source("domain", "OrderLine.kt").exists())
    }
}
