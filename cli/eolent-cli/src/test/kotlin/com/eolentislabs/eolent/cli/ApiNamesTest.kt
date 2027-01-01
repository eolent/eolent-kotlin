package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A name of two words has a hyphen in its path (hub `spec/api-conventions.md` section 2); an entity that exists keeps its own. */
class ApiNamesTest {
    private val app = Files.createTempDirectory("eolent-names-test")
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

    private fun ok(vararg args: String) {
        val (code, report) = eolent(*args)
        assertEquals(0, code, report.toString())
    }

    private val manifestFile = app.resolve("modules/tax/tax-api/src/main/resources/META-INF/eolent/modules/tax/module.json")

    private fun paths() = mapper.readTree(manifestFile.readText())["operations"].toList().map { it["path"].asString() }

    private fun sources(): List<Path> =
        Files.walk(app).use { files ->
            files.filter { it.isRegularFile() && (it.toString().endsWith(".kt") || it.toString().endsWith(".json")) }.toList()
        }

    @Test
    fun `a word begins at a capital, and an abbreviation is one word, as in eolent-dotnet`() {
        val plurals =
            listOf("Products", "PartyCustomers", "WorkItems", "VATClasses", "VATRates", "Line2Items", "VAT") +
                listOf("APIs", "URLsLists", "ITIssues")
        val paths =
            listOf("products", "party-customers", "work-items", "vat-classes", "vat-rates", "line2-items", "vat") +
                listOf("apis", "urls-lists", "it-issues")
        assertEquals(paths, plurals.map(ApiNames::apiPath))
        val entities = listOf("Product", "PartyCustomer", "WorkItem", "VATClass", "VATRate", "VAT")
        val ids = listOf("productId", "partyCustomerId", "workItemId", "vatClassId", "vatRateId", "vatId")
        assertEquals(ids, entities.map { ApiNames.variable(it) + "Id" })
    }

    @Test
    fun `a new entity of two words has the hyphen and a camel case id`() {
        ok("module", "add", "Tax", "--entity", "VATClass", "--plural", "VATClasses", "--delete")
        assertTrue("/api/v1/vat-classes" in paths())
        assertTrue("/api/v1/vat-classes/{vatClassId}" in paths())
        val definition = mapper.readTree(app.resolve("modules/tax/entities/VATClass.json").readText())
        assertEquals(listOf("vat-classes", "vatClassId"), listOf("apiPath", "idParam").map { definition[it].asString() })
    }

    @Test
    fun `a path that another module serves is refused by both commands, with nothing written`() {
        ok("module", "add", "Tax", "--entity", "Rate")
        ok("module", "add", "Sales", "--entity", "Order")
        for (command in listOf("module add Stock --entity Rate", "entity add Charge --module Sales --plural Rates")) {
            val (code, report) = eolent(*command.split(' ').toTypedArray())
            assertEquals(1, code, report.toString())
            assertTrue("/api/v1/rates is already served by the module tax" in report["error"].asString(), report.toString())
        }
        assertFalse(Files.exists(app.resolve("modules/stock")))
        assertFalse(Files.exists(app.resolve("modules/sales/entities/Charge.json")))
        // A repeat of an entity that exists is not a new path.
        ok("entity", "add", "Rate", "--module", "Tax")
    }

    @Test
    fun `the commands on an entity of an earlier release take its path and its id from its own code`() {
        ok("module", "add", "Tax", "--entity", "VATClass", "--plural", "VATClasses", "--delete", "--hard-delete")
        madeByAnEarlierRelease()

        ok("action", "add", "Tax", "VATClass", "approve")
        ok("attachments", "add", "Tax", "VATClass")
        ok("entity", "soft-delete", "Tax", "VATClass")

        val item = "/api/v1/v-a-t-classes/{vATClassId}"
        val expected = listOf("$item/actions/approve", "$item/files", "$item/actions/restore", "$item/actions/purge")
        assertTrue(paths().containsAll(expected), paths().toString())
        assertFalse(sources().any { "vat-classes" in it.readText() || "vatClassId" in it.readText() })
    }

    // As an earlier release wrote it: every letter of the abbreviation a word of its own.
    private fun madeByAnEarlierRelease() {
        sources().forEach { file ->
            val text = file.readText()
            val old = text.replace("vat-classes", "v-a-t-classes").replace(Regex("\\bvatClass(?![a-z])"), "vATClass")
            if (old != text) file.writeText(old)
        }
    }

    private val definitionFile = app.resolve("modules/tax/entities/VATClass.json")

    private val entityAdd =
        arrayOf("entity", "add", "VATClass", "--module", "Tax", "--plural", "VATClasses", "--delete", "--hard-delete") +
            arrayOf("--field", "name:string:required", "--field", "parent:guid:ref=VATClass")

    @Test
    fun `entity add again on an entity of an earlier release leaves its manifest and definition as they are`() {
        ok("module", "add", "Tax", "--entity", "Rate", "--plural", "Rates")
        ok(*entityAdd)
        madeByAnEarlierRelease()
        val manifest = manifestFile.readText()
        val definition = definitionFile.readText()

        ok(*entityAdd)
        assertEquals(manifest, manifestFile.readText())
        assertEquals(definition, definitionFile.readText())

        ok(*entityAdd, "--attachments")
        val operations = mapper.readTree(manifestFile.readText())["operations"].toList()
        val files = operations.filter { "/files" in it["path"].asString() }
        assertEquals(4, files.size, operations.toString())
        assertTrue(files.all { it["path"].asString().startsWith("/api/v1/v-a-t-classes/{vATClassId}/files") })
        val after = mapper.readTree(definitionFile.readText())
        assertEquals(listOf("v-a-t-classes", "vATClassId"), listOf("apiPath", "idParam").map { after[it].asString() })
        val self = after["references"]["parent"]
        assertEquals(listOf("v-a-t-classes", "vATClassId"), listOf("apiPath", "idParam").map { self[it].asString() })
        assertFalse(sources().any { "vat-classes" in it.readText() || "vatClassId" in it.readText() })
    }

    @Test
    fun `entity add with attachments does not write over a definition that says something else`() {
        ok("module", "add", "Tax", "--entity", "Rate", "--plural", "Rates")
        ok(*entityAdd)
        definitionFile.writeText(definitionFile.readText().replace("vat-classes", "vat-kinds"))
        val before = sources().associateWith { it.readText() }

        val (code, report) = eolent(*entityAdd, "--attachments")

        assertEquals(1, code, report.toString())
        val refused = report["steps"].toList().filter { it["status"].asString() == "failed" }.map { it["target"].asString() }
        assertEquals(listOf("modules/tax/entities/VATClass.json"), refused, report.toString())
        assertEquals(before, sources().associateWith { it.readText() })
    }

    @Test
    fun `an entity whose manifest has no operations of it takes the rule of a new one`() {
        val manifest = mapper.readTree("""{"operations":[{"entity":"Rate","operationId":"taxRatesList","path":"/api/v1/r"}]}""")
        val route = ApiRoute.of(manifest, "VATClass", "VATClasses")
        assertEquals(ApiRoute("vat-classes", "vatClass"), route)
        assertEquals("/api/v1/vat-classes/{vatClassId}", route.item)
        assertEquals(route, ApiRoute.of(mapper.readTree("{}"), "VATClass", "VATClasses"))
    }
}
