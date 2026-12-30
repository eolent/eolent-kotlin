package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ToolRunner
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `eolent db import --generate` from the report of the sample shop: what it writes and what it refuses. The code it
 * writes is built and run by a generated application (see the pull request that added it).
 */
class DbGenerateTest {
    @TempDir
    lateinit var app: Path

    private var output = ""

    @BeforeTest
    fun `an application with the report of the sample shop`() {
        put("eolent.json", """{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        put("settings.gradle.kts", "$anchor their includes below this line).\n")
        put("build.gradle.kts", "$anchor one line per module below this one).\n")
        put("import/Shop.import.json", checkNotNull(javaClass.getResource("/db-import/dotnet/shop.import.json")).readText())
    }

    private fun put(
        file: String,
        text: String,
    ) {
        app.resolve(file).parent.createDirectories()
        app.resolve(file).writeText(text)
    }

    private fun read(file: String) = app.resolve(file).readText()

    private fun change(
        module: String = "Shop",
        change: (ImportReport) -> Unit,
    ) {
        val report = ReportJson.read(read("import/$module.import.json"), module)
        change(report)
        put("import/$module.import.json", ReportJson.write(report))
    }

    private fun answer() =
        change { report ->
            report.compatibility.forEach { it.answer = "safe" }
            report.tables.flatMap { it.columns }.forEach { it.timestamp?.confirmed = true }
        }

    private fun generate(vararg words: String): Int {
        val bytes = ByteArrayOutputStream()
        val stream = PrintStream(bytes, true, Charsets.UTF_8)
        val runner = ToolRunner { _, _ -> error("nothing runs") }
        val exit = CliApp(stream, stream, runner).run(listOf("db", "import", "--generate") + words, app)
        output = bytes.toString(Charsets.UTF_8)
        return exit
    }

    private fun api(file: String) = "modules/shop/shop-api/src/main/$file"

    private val manifest get() = read(api("resources/META-INF/eolent/modules/shop/module.json"))

    @Test
    fun `an open question stops it before anything is written`() {
        assertEquals(1, generate("--module", "Shop"))
        assertTrue("compatibility.triggers" in output, output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `it takes no database option`() {
        assertEquals(2, generate("--module", "Shop", "--schema", "shop"), output)
    }

    @Test
    fun `it writes a read-only module with hyphenated paths, and never writes it again`() {
        answer()
        assertEquals(0, generate("--module", "Shop"), output)
        assertTrue("\"/api/v1/party-customers/{partyCustomerId}\"" in manifest)
        assertTrue("\"boundTenant\"" in manifest)
        assertFalse("\"POST\"" in manifest, "read-only")
        val definition = read("modules/shop/entities/PartyCustomer.json")
        assertTrue("\"apiPath\" : \"party-customers\"" in definition, definition)
        assertTrue("\"create\" : false" in definition, definition)
        val controller = read(api("kotlin/com/example/tickets/shop/api/PartyCustomersController.kt"))
        assertTrue("@EolentImported" in controller && "PostMapping" !in controller)
        val row = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/ShopPartiesRow.kt")
        assertTrue("@BoundTenant(\"shop\")" in row && "@field:ImportedIdentifier" in row, row)
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/ShopImportTest.kt").exists())
        assertTrue("eolent.bound-tenants.shop" in output, output)

        assertEquals(1, generate("--module", "Shop"))
        assertTrue("never rewritten" in output, output)
    }

    @Test
    fun `the total counts the same rows as the list, over every part of a record`() {
        answer()
        assertEquals(0, generate("--module", "Shop"), output)
        val store =
            read(
                "modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/" +
                    "JpaPartyCustomerStore.kt",
            )
        val joined = Regex("""from (ShopPartiesRow r join .*?)\$\{where""")
        val queries = joined.findAll(store).map { it.groupValues[1] }.toList()
        // The list and the count.
        assertEquals(2, queries.size, store)
        assertEquals(queries[0], queries[1])
    }

    @Test
    fun `a dry run writes nothing`() {
        answer()
        assertEquals(0, generate("--module", "Shop", "--dry-run"), output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `a column without an enforced foreign key is optional`() {
        answer()
        change { report ->
            report.tables
                .single { it.table == "products" }
                .columns
                .single { it.column == "category_id" }
                .references!!
                .enforced = false
        }
        assertEquals(0, generate("--module", "Shop"), output)
        val product = read("modules/shop/shop-application/src/main/kotlin/com/example/tickets/shop/application/Product.kt")
        assertTrue("val categoryId: UUID?," in product, product)
    }

    @Test
    fun `a module it refers to has to be generated first`() {
        answer()
        change { report ->
            val column =
                report.tables
                    .single { it.table == "orders" }
                    .columns
                    .single { it.column == "customer_id" }
            column.references!!.module = "Crm"
            column.references!!.entity = "Customer"
        }
        assertEquals(1, generate("--module", "Shop"))
        assertTrue("--module Crm --generate" in output, output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `the application's readiness test asks liveness afterwards`() {
        answer()
        put(
            "src/test/kotlin/com/example/tickets/TicketsApplicationTest.kt",
            """
            |class TicketsApplicationTest {
            |        @Test
            |        fun `the host is ready`() {
            |            client.get().uri("/health/ready").exchange().expectStatus().isOk
            |        }
            |}
            |
            """.trimMargin(),
        )
        assertEquals(0, generate("--module", "Shop"), output)
        val test = read("src/test/kotlin/com/example/tickets/TicketsApplicationTest.kt")
        assertTrue("/health/live" in test && "uri(\"/health/ready\")" !in test, test)
    }
}
