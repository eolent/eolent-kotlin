package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `entity add --number` (hub ADR 0056); that the generated code builds and numbers is checked on a real database. */
class EntityNumberTest {
    private val app = Files.createTempDirectory("eolent-number-test")
    private val mapper = JsonMapper.builder().build()
    private val runner = ToolRunner { _, _ -> error("nothing runs without --ui") }

    init {
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        app.resolve("settings.gradle.kts").writeText("$anchor their includes below this line).\n")
        app.resolve("build.gradle.kts").writeText("$anchor one line per module below this one).\n")
        assertEquals(0, eolent("module", "add", "Sales", "--entity", "Customer").first)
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

    private fun source(
        layer: String,
        file: String,
    ) = app.resolve("modules/sales/sales-$layer/src/main/kotlin/com/example/tickets/sales/$layer/$file.kt").readText()

    @Test
    fun `a numbered entity takes its number from a series, and no request holds it`() {
        val (code, report) = eolent("entity", "add", "Order", "--module", "Sales", "--field", "note:string", "--number", "Number")

        assertEquals(0, code, report.toString())
        val domain = source("domain", "Order")
        assertContains(domain, "var number: String = \"\"")
        assertContains(domain, "const val NUMBER_SERIES = \"sales.order\"")
        val store = source("infrastructure", "JpaOrderStore")
        assertContains(store, "RequiresNumber")
        assertContains(store, "open var number: String? = null")
        assertContains(store, ".also { row -> row.numbering = order }")
        assertFalse("row.number = order.number" in store)
        val useCases = source("application", "Orders")
        assertContains(useCases, "sequences.ensure(Order.NUMBER_SERIES)")
        assertContains(useCases, "number = \"\",")
        assertContains(useCases, "audit.recordChangeAfterNumbering(outbox, MODULE, ENTITY, AuditKind.CREATE")
        assertContains(useCases, "if (order.number.isNotEmpty()) it.put(\"number\", order.number)")
        assertFalse("\"number\", " in useCases.substringAfter("private fun newRow").substringBefore("private fun add").replace("put(", ""))
        val migration =
            Files.walk(app.resolve("src/main/resources/db/migration/postgresql")).use { files ->
                files
                    .filter { it.fileName.toString().endsWith("order.sql") }
                    .findFirst()
                    .get()
                    .readText()
            }
        assertContains(migration, "(tenant_id, number);")
        assertFalse(Regex("""number varchar\(32\) not null""").containsMatchIn(migration))
        val definition = mapper.readTree(app.resolve("modules/sales/entities/Order.json").readText())
        assertEquals("number", definition["display"].asString())
        val first = definition["fields"][0]
        assertEquals("number", first["name"].asString())
        assertTrue(first["readOnly"].asBoolean())
    }

    @Test
    fun `a number of two words, and an entity that refers to a numbered one`() {
        assertEquals(0, eolent("entity", "add", "Ticket", "--module", "Sales", "--number", "TicketNumber").first)
        val (code, report) =
            eolent("entity", "add", "Line", "--module", "Sales", "--field", "name:string", "--field", "ticketId:guid:ref=Ticket:required")

        assertEquals(0, code, report.toString())
        assertContains(source("domain", "Ticket"), "var ticketNumber: String = \"\"")
        val test = app.resolve("src/test/kotlin/com/example/tickets/LinesApiTest.kt").readText()
        // The row a test refers to is made by the use case, which numbers it: the body holds no number.
        assertFalse("\"ticketNumber\" to" in test)
    }

    @Test
    fun `the test of a department's entity without a required field names the department alone`() {
        val command = "entity add Claim --module Sales --field amount:decimal --owned department --number Number"
        assertEquals(0, eolent(*command.split(' ').toTypedArray()).first)

        val test = app.resolve("src/test/kotlin/com/example/tickets/ClaimsApiTest.kt").readText()
        assertContains(test, "mapOf<String, Any?>(\"departmentId\" to department)")
    }

    @Test
    fun `a number whose unique index name the databases cannot hold is refused with nothing written`() {
        // ux_sales_<entity>_number: 63 bytes with 47 letters of the entity's name, 64 with 48.
        val (code, report) = eolent("entity", "add", "A" + "b".repeat(47), "--module", "Sales", "--number", "Number")

        assertTrue(code != 0)
        assertContains(report["error"].asString(), "the unique index of the number (ux_sales_a")
        assertContains(report["error"].asString(), "would be 64 bytes long")
        assertFalse(Files.exists(app.resolve("modules/sales/entities/A" + "b".repeat(47) + ".json")))
        assertEquals(0, eolent("entity", "add", "A" + "b".repeat(46), "--module", "Sales", "--number", "Number").first)
    }

    @Test
    fun `a number that cannot be given is refused with nothing written`() {
        val cases =
            listOf(
                "entity add Order --module Sales --field number:string --number Number" to "remove the --field number",
                "entity add Order --module Sales --number id" to "id",
                "entity add Order --module Sales --no-create --number Number" to "--number with --no-create",
                "entity add Order --module Sales --lookup --number Number" to "codes, not numbers",
                "module add Stock --entity Order --number Number" to "an option of entity add",
            )
        for ((command, said) in cases) {
            val (code, report) = eolent(*command.split(' ').toTypedArray())
            assertTrue(code != 0, command)
            assertContains(report["error"].asString(), said)
        }
        assertFalse(Files.exists(app.resolve("modules/sales/entities/Order.json")))
        assertFalse(Files.exists(app.resolve("modules/stock")))
    }
}
