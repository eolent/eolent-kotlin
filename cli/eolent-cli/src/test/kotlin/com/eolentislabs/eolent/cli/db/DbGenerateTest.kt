package com.eolentislabs.eolent.cli.db

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.ProcessRunner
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

    private fun generate(): Int {
        val bytes = ByteArrayOutputStream()
        val stream = PrintStream(bytes, true, Charsets.UTF_8)
        val exit = CliApp(stream, stream, ProcessRunner).run(listOf("db", "import", "--module", "Shop", "--generate"), app)
        output = bytes.toString(Charsets.UTF_8)
        return exit
    }

    private fun texts(): Map<String, String> =
        app
            .toFile()
            .walk()
            .filter { it.isFile }
            .associate { it.relativeTo(app.toFile()).invariantSeparatorsPath to it.readText() }

    @Test
    fun `a path that another module serves is refused before anything is written`() {
        answer()
        val path = "/api/v1/products"
        put(
            "modules/stock/stock-api/src/main/resources/META-INF/eolent/modules/stock/module.json",
            """{"name":"stock","operations":[{"path":"$path"}]}""",
        )
        val before = texts()

        assertTrue(generate() != 0, output)

        assertTrue("$path is already served by the module stock" in output, output)
        assertTrue("import/Shop.import.json" in output, output)
        assertEquals(before, texts(), output)
    }

    @Test
    fun `a second run writes what changed and leaves a file that a person changed`() {
        answer()
        assertEquals(0, generate(), output)
        val record = GeneratedRecord.parse(read("import/Shop.generated.json"), "record")
        assertTrue(record.files.values.all { it.generated == it.written })
        val before = texts()

        assertEquals(0, generate(), output)
        assertEquals(before, texts(), output)
        assertTrue("nothing that is generated changed" in output, output)

        val mine = record.files.keys.single { it.endsWith("/Product.kt") && "-application" in it }
        val changed = "// kept by hand\n" + read(mine)
        put(mine, changed)
        change { report ->
            report.tables.single { it.table == "products" }.columns +=
                ReportColumn(column = "note", databaseType = "text", nullable = true, use = "field", property = "note", type = "string")
        }

        assertEquals(0, generate(), output)

        assertEquals(changed, read(mine))
        assertTrue("by hand" in output && mine in output, output)
        val patch = read("import/Shop.patch")
        assertTrue(patch.startsWith("--- a/$mine\n+++ b/$mine\n@@ "), patch)
        assertTrue("note" in patch && "kept by hand" !in patch, patch)
        assertTrue(texts().any { (path, text) -> path.endsWith("Product.json") && "\"note\"" in text })

        // The same report again: nothing is said twice or written over.
        assertEquals(0, generate(), output)
        assertEquals(changed, read(mine))
        assertFalse(app.resolve("import/Shop.2.patch").exists())
    }

    @Test
    fun `a second run that is stopped by a conflict writes and deletes nothing`() {
        answer()
        switchWritingOn()
        assertEquals(0, generate(), output)
        val record = GeneratedRecord.parse(read("import/Shop.generated.json"), "record")
        val mine = record.files.keys.single { it.endsWith("/Product.kt") && "-application" in it }
        put(mine, "// kept by hand\n" + read(mine))
        // Writing off takes files away, the column changes others, and the changed file gets a patch.
        change { report ->
            report.entities.single { it.name == "Product" }.writing = ReportWriting(false, "no", "no")
            report.tables.single { it.table == "products" }.columns +=
                ReportColumn(column = "note", databaseType = "text", nullable = true, use = "field", property = "note", type = "string")
        }
        val settings = read("settings.gradle.kts")
        put("settings.gradle.kts", "// the anchor line is gone\n")
        val before = texts()

        assertTrue(generate() != 0, output)

        assertTrue("nothing was written" in output, output)
        assertEquals(before, texts(), output)

        // With the line back the same run does all of it.
        put("settings.gradle.kts", settings)
        assertEquals(0, generate(), output)
        assertTrue(app.resolve("import/Shop.patch").exists(), output)
        assertTrue(record.files.keys.any { !app.resolve(it).exists() }, output)
    }

    @Test
    fun `a generated file that a person removed stays removed and gets no patch`() {
        answer()
        assertEquals(0, generate(), output)
        val record = GeneratedRecord.parse(read("import/Shop.generated.json"), "record")
        val mine = record.files.keys.single { it.endsWith("/Product.kt") && "-application" in it }
        app.resolve(mine).toFile().delete()
        change { report ->
            report.tables.single { it.table == "products" }.columns +=
                ReportColumn(column = "note", databaseType = "text", nullable = true, use = "field", property = "note", type = "string")
        }

        assertEquals(0, generate(), output)

        assertFalse(app.resolve(mine).exists(), output)
        assertTrue("it was removed after it was generated" in output, output)
        assertFalse(app.resolve("import/Shop.patch").exists())
    }

    @Test
    fun `a module without a record of what was generated is not touched`() {
        answer()
        assertEquals(0, generate(), output)
        app.resolve("import/Shop.generated.json").toFile().delete()
        val before = texts()

        assertEquals(1, generate(), output)

        assertEquals(before, texts())
        assertTrue("nothing of it is changed" in output, output)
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
    fun `it writes a read-only module with hyphenated paths, and never writes over it`() {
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

        assertEquals(0, generate("--module", "Shop"), output)
        assertTrue("nothing that is generated changed" in output, output)
        app.resolve("import/Shop.generated.json").toFile().delete()
        assertEquals(1, generate("--module", "Shop"))
        assertTrue("never rewritten" in output, output)
    }

    private fun switchWritingOn(entity: String = "Product") =
        change { report ->
            val written = report.entities.single { it.name == entity }
            written.writing = ReportWriting(true, "no", "no")
            report.tables
                .filter { it.table in written.allTables() }
                .flatMap { it.columns }
                .filter { it.required != null && it.use != "key" }
                .forEach { it.required!!.answer = "request" }
        }

    @Test
    fun `an entity whose writing is on is created and changed, and the others stay read-only`() {
        answer()
        switchWritingOn()
        assertEquals(0, generate("--module", "Shop"), output)
        assertTrue("\"Shop.Products.Create\"" in manifest && "\"Shop.Products.Update\"" in manifest, manifest)
        assertTrue("\"Shop.Product.Duplicate\"" in manifest, manifest)
        assertFalse("\"Shop.PartyCustomers.Create\"" in manifest)
        val definition = read("modules/shop/entities/Product.json")
        assertTrue("\"create\" : true" in definition && "\"update\" : true" in definition, definition)
        val controller = read(api("kotlin/com/example/tickets/shop/api/ProductsController.kt"))
        assertTrue("@PostMapping" in controller && "ifMatch = true" in controller, controller)
        val row = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/ShopProductsRow.kt")
        assertTrue("@DynamicInsert" in row && "GenerationType.IDENTITY" in row, row)
        val writer = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaProductWriter.kt")
        assertTrue("ImportedRows.lock(" in writer, writer)
    }

    @Test
    fun `a key that cannot be had keeps writing off`() {
        answer()
        switchWritingOn()
        change { report ->
            report.tables
                .single { it.table == "products" }
                .key!!
                .generated = false
        }
        assertEquals(1, generate("--module", "Shop"))
        assertTrue("a key that the database does not give" in output, output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `delete switched on in the report removes the parts first and needs writing`() {
        answer()
        change { report -> report.entities.single { it.name == "Product" }.delete = true }
        assertEquals(1, generate("--module", "Shop"))
        assertTrue("Product: delete needs writing to be switched on" in output, output)

        switchWritingOn()
        assertEquals(0, generate("--module", "Shop"), output)

        assertTrue("\"shopProductsDelete\"" in manifest, manifest)
        val writer = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaProductWriter.kt")
        assertTrue("override fun delete(key:" in writer && "em.remove(" in writer, writer)
        val controller = read(api("kotlin/com/example/tickets/shop/api/ProductsController.kt"))
        assertTrue("@DeleteMapping" in controller, controller)
        assertTrue(
            "\"delete\" : true" in read("modules/shop/entities/Product.json") ||
                "\"delete\": true" in read("modules/shop/entities/Product.json"),
        )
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
    fun `a list sorted by a column of a part that may be missing has the records without a value last`() {
        answer()
        change { report ->
            val customer = report.entities.single { it.name == "PartyCustomer" }
            customer.optionalParts = mutableListOf(ReportPart("party_persons", "kind", "P"), ReportPart("party_companies", "kind", "C"))
            report.entities.removeAll { it.name == "PartyPerson" || it.name == "PartyCompany" }
            customer.sortBy = customer.sortBy.orEmpty() + "birthDate"
        }

        assertEquals(0, generate(), output)

        val store = texts().entries.single { it.key.endsWith("JpaPartyCustomerStore.kt") }.value
        assertTrue("nulls last" in store, store)
        assertTrue("\"birthDate\"" in store, store)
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
    fun `an application with a written entity gets the test of the writers`() {
        answer()
        switchWritingOn()
        assertEquals(0, generate("--module", "Shop"), output)

        val test = read("src/test/kotlin/com/example/tickets/ShopWriteTest.kt")

        assertTrue("class ShopWriteTest" in test, test)
        assertTrue("Product refuses a version that the other application made old and writes nothing" in test, test)
        assertTrue("GENERATED BY DEFAULT AS IDENTITY" in test, test)
        assertFalse("PartyCustomer is created" in test, "read-only")
    }

    @Test
    fun `a read-only module has no test of writers`() {
        answer()
        assertEquals(0, generate("--module", "Shop"), output)

        assertFalse(app.resolve("src/test/kotlin/com/example/tickets/ShopWriteTest.kt").exists())
    }

    @Test
    fun `a name of a code that is not one word is refused before a file is written`() {
        answer()
        change { report ->
            val coded = report.tables.flatMap { it.columns }.first { !it.codes.isNullOrEmpty() && it.use != "skip" }
            coded.codes!!.first().name = "Natural person"
        }

        assertEquals(1, generate("--module", "Shop"), output)

        assertTrue("is \"Natural person\", and a name is one PascalCase word" in output, output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `a second run names the screens that show what a definition was`() {
        answer()
        assertEquals(0, generate("--module", "Shop"), output)
        put("web/package.json", "{}")

        assertEquals(0, generate("--module", "Shop", "--ui", "--dry-run"), output)
        assertFalse("are left as they are" in output, output)

        change { report ->
            report.tables.single { it.table == "products" }.columns +=
                ReportColumn(column = "note", databaseType = "text", nullable = true, use = "field", property = "note", type = "string")
        }
        assertEquals(0, generate("--module", "Shop", "--ui", "--dry-run"), output)

        assertTrue("The screens of Product are left as they are" in output, output)
    }

    @Test
    fun `screens are asked for only of an application that has a web`() {
        answer()

        assertEquals(1, generate("--module", "Shop", "--ui"), output)

        assertTrue("eolent web add" in output, output)
        assertFalse(app.resolve("modules").exists())
    }

    @Test
    fun `the definitions say what the screens need, and every list searches`() {
        answer()
        assertEquals(0, generate("--module", "Shop"), output)

        val definition = read("modules/shop/entities/Order.json")
        assertTrue("\"externalChanges\" : true" in definition && "\"search\" : true" in definition, definition)
        // Its list filters by each of its references, so the screens put its section under the records it refers to.
        assertTrue("listFilters" !in definition, definition)
        val controller = read("modules/shop/shop-api/src/main/kotlin/com/example/tickets/shop/api/OrdersController.kt")
        assertTrue("ListFilter(\"status\", ListFilterType.TEXT)" in controller, controller)
        val queries = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaOrderStore.kt")
        assertTrue("right(cast(" in queries, queries)
    }

    @Test
    fun `an entity that is a record of a referred one says so for the screens`() {
        answer()
        // A promotion is a category that has a row in one more table.
        change { report ->
            report.entities.first { it.name == "Category" }.rootOnly = true
            report.entities +=
                ReportEntity("Promotion", "Promotions", "categories", listOf("promotions"), displayField = "name")
            report.tables +=
                ReportTable(
                    table = "promotions",
                    key = ReportKey("category_id", "int", "integer"),
                    adoption = ReportAdoption("none", "xmin"),
                    columns =
                        mutableListOf(
                            ReportColumn("category_id", "integer", use = "key"),
                            ReportColumn("ends_on", "date", property = "endsOn", type = "date"),
                        ),
                )
        }
        assertEquals(0, generate("--module", "Shop"), output)

        // A product refers to a category, and a promotion is a category: its page shows the products too.
        val promotion = read("modules/shop/entities/Promotion.json")
        assertTrue("\"sameRecordAs\" : [ \"Category\" ]" in promotion, promotion)
        val category = read("modules/shop/entities/Category.json")
        assertTrue("sameRecordAs" !in category, category)
        // What the report says names a row, the screens use too.
        assertTrue("\"display\" : \"name\"" in category, category)
    }

    @Test
    fun `a report answered before the question about a shown key generates with the key on the server`() {
        answer()
        change { report -> report.tables.forEach { it.key?.shown = null } }

        assertEquals(0, generate("--module", "Shop"), output)

        assertNoNumber()
    }

    @Test
    fun `an open question about a shown key does not stop the generator`() {
        // What the next import adds to a report that was answered before: the question, not answered.
        answer()
        change { report ->
            report.tables
                .single { it.table == "orders" }
                .key!!
                .shown = ReportShownKey()
        }

        assertEquals(0, generate("--module", "Shop"), output)

        assertNoNumber()
    }

    private fun assertNoNumber() {
        val order = "modules/shop/shop-application/src/main/kotlin/com/example/tickets/shop/application/Order.kt"
        assertTrue("val number" !in read(order), output)
    }

    @Test
    fun `a key that people use is a read-only number that names the record and is searched`() {
        answer()
        change { report ->
            report.tables
                .single { it.table == "orders" }
                .key!!
                .shown = ReportShownKey("yes")
        }

        assertEquals(0, generate("--module", "Shop"), output)

        val definition = read("modules/shop/entities/Order.json")
        assertTrue("\"display\" : \"number\"" in definition, definition)
        val store = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaOrderStore.kt")
        // The key of this table has 64 bits: the API gives the number as a string of its digits.
        assertTrue(
            "r.key = :number" in store && "number = r.key.toString()" in store &&
                "toLongOrNull()?.takeIf { it.toString() == asked }" in store,
            store,
        )
        assertTrue("it.number.toString()" !in store, store)
        val controller = read("modules/shop/shop-api/src/main/kotlin/com/example/tickets/shop/api/OrdersController.kt")
        assertTrue("ListFilter(\"number\"" in controller && "\"number\"" in controller.substringAfter("sortable = ["), controller)
        val record = read("modules/shop/shop-application/src/main/kotlin/com/example/tickets/shop/application/Order.kt")
        assertTrue("val number: String," in record && "constraints.Pattern(regexp = \"^(0|-?[1-9][0-9]*)\$\")" in record, record)
        val number = definition.substringAfter("\"name\" : \"number\"").substringBefore("}")
        // The screens show and export it as the 64-bit number it is; only the API's answer holds it as a string.
        assertTrue("\"type\" : \"long\"" in number, definition)
        assertTrue("jakarta.validation-api" in read("modules/shop/shop-application/build.gradle.kts"))
    }

    @Test
    fun `the number of a 32-bit key stays an integer`() {
        answer()
        change { report ->
            val key = report.tables.single { it.table == "orders" }.key!!
            key.type = "int"
            key.databaseType = "integer"
            key.shown = ReportShownKey("yes")
        }

        assertEquals(0, generate("--module", "Shop"), output)

        val record = read("modules/shop/shop-application/src/main/kotlin/com/example/tickets/shop/application/Order.kt")
        assertTrue("val number: Int," in record && "Pattern" !in record, record)
        val store = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaOrderStore.kt")
        assertTrue("it.number.toString()" in store && "toIntOrNull()?.takeIf { it.toString() == asked }" in store, store)
        assertTrue("jakarta.validation" !in read("modules/shop/shop-application/build.gradle.kts"))
    }

    @Test
    fun `a wrong answer about a shown key is named`() {
        answer()
        listOf(
            ReportShownKey("maybe") to "key.shown.answer is yes, no or null",
            ReportShownKey("yes", "status") to "key.shown.property",
            ReportShownKey("yes", "id") to "key.shown.property",
        ).forEach { (shown, error) ->
            change { report ->
                report.tables
                    .single { it.table == "orders" }
                    .key!!
                    .shown = shown
            }

            assertEquals(1, generate("--module", "Shop"), output)
            assertTrue(error in output, output)
        }
    }

    @Test
    fun `the owner's columns are written in their order, and an unknown one is refused`() {
        answer()
        change { report -> report.entities.single { it.name == "Order" }.columns = listOf("status", "customerId") }

        assertEquals(0, generate("--module", "Shop"), output)

        val definition = read("modules/shop/entities/Order.json")
        assertTrue("\"columns\" : [ \"status\", \"customerId\" ]" in definition, definition)

        app.resolve("modules").toFile().deleteRecursively()
        change { report -> report.entities.single { it.name == "Order" }.columns = listOf("colour") }
        assertEquals(1, generate("--module", "Shop"), output)
        assertTrue("columns names colour" in output, output)
    }

    @Test
    fun `a code of the list is searched with what names the record`() {
        answer()
        change { report -> report.entities.single { it.name == "Product" }.searchBy = listOf("sku") }

        assertEquals(0, generate("--module", "Shop"), output)

        val store = read("modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaProductStore.kt")
        assertTrue("lower(r.name) like :search escape '!' or lower(r.sku) like :search escape '!'" in store, store)

        app.resolve("modules").toFile().deleteRecursively()
        change { report -> report.entities.single { it.name == "Product" }.searchBy = listOf("colour") }
        assertEquals(1, generate("--module", "Shop"), output)
        assertTrue("searchBy names colour, which is not a text of it" in output, output)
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
