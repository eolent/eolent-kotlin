package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Base64
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val REPORT = """
{ "formatVersion": 1, "module": "Sales", "database": "postgresql", "schema": "public",
  "entities": [
    { "name": "OrderLine", "plural": "OrderLines", "root": "order_line" },
    { "name": "Order", "plural": "Orders", "root": "orders" },
    { "name": "AuditNote", "plural": "AuditNotes", "root": "audit_note" }
  ],
  "tables": [
    { "table": "order_line", "decision": "import", "key": { "column": "id" }, "columns": [
        { "column": "id", "use": "key" },
        { "column": "order_id", "use": "reference", "property": "OrderId", "references": { "table": "orders" } },
        { "column": "amount", "property": "Amount" } ] },
    { "table": "orders", "decision": "import", "key": { "column": "id" }, "columns": [
        { "column": "id", "use": "key" },
        { "column": "number", "property": "Number" },
        { "column": "placed_on", "property": "PlacedOn" },
        { "column": "state", "property": "State", "codes": [ { "value": "1", "name": "Open" } ] },
        { "column": "fax", "property": "Fax" },
        { "column": "portal_password", "use": "secret" } ] },
    { "table": "audit_note", "decision": "import", "key": { "column": "id" }, "columns": [] },
    { "table": "sessions", "decision": "skip", "reason": "technical", "columns": [] }
  ] }
"""

/** `eolent load add` and the load commands, on a small application with invented data. */
class LoadAddTest {
    private val root = Files.createTempDirectory("eolent-load-test")
    private val out = ByteArrayOutputStream()
    private val commands = mutableListOf<List<String>>()
    private var exit = 0
    private val mapper = JsonMapper.builder().build()

    init {
        write("eolent.json", """{ "stack": "kotlin", "name": "Acme", "package": "com.example.acme" }""")
        write("settings.gradle.kts", "rootProject.name = \"acme\"\n")
        write(
            "gradle/libs.versions.toml",
            """
            |[libraries]
            |eolent-kernel = { module = "com.eolentislabs.eolent:eolent-kernel", version.ref = "eolent" }
            |
            |[plugins]
            |
            """.trimMargin(),
        )
        write(".gitignore", "build/\n")
        write("modules/sales/sales-api/src/main/resources/META-INF/eolent/modules/sales/module.json", """{ "name": "sales" }""")
        entity(
            "Order",
            "Orders",
            """{"name":"number","type":"string","required":true}, {"name":"placedOn","type":"date","required":true},
               {"name":"state","type":"string","required":true}, {"name":"note","type":"string","required":false}""",
        )
        entity(
            "OrderLine",
            "OrderLines",
            """{"name":"orderId","type":"guid","required":true,"reference":"Order"},
               {"name":"amount","type":"decimal","required":true}""",
        )
    }

    @AfterTest
    fun clean() {
        root.toFile().deleteRecursively()
    }

    private fun entity(
        name: String,
        plural: String,
        fields: String,
        create: String = "fun create(body: Map<String, Any?>) = TODO()\nfun update(id: String) = TODO()",
    ) {
        write(
            "modules/sales/entities/$name.json",
            """{ "definitionVersion": 2, "module": "Sales", "entity": "$name", "plural": "$plural", "fields": [ $fields ] }""",
        )
        val code = "src/main/kotlin/com/example/acme/sales"
        write("modules/sales/sales-application/$code/application/$plural.kt", "class $plural {\n$create\n}\n")
        write("modules/sales/sales-infrastructure/$code/infrastructure/Jpa${name}Store.kt", "open class ${name}Row()\n")
    }

    private fun write(
        path: String,
        text: String,
    ) {
        val file = root.resolve(path)
        file.parent.createDirectories()
        file.writeText(text)
    }

    private fun read(path: String): String = root.resolve(path).readText()

    private fun run(vararg words: String): Int {
        val runner =
            ToolRunner { command, _ ->
                commands += command
                // The path has the separators of the machine.
                val program = command.first().replace('\\', '/')
                ToolResult(if ("/bin/" in program) exit else 0, "answer\n", "")
            }
        val stream = PrintStream(out, true)
        return CliApp(stream, stream, runner, webEnvironment = emptyMap()).run(words.toList(), root)
    }

    private fun texts(node: JsonNode): List<String> = (0 until node.size()).map { node[it].asString() }

    private fun ids(
        node: JsonNode,
        name: String,
    ): List<String> = (0 until node.size()).map { node[it][name].asString() }

    @Test
    fun `a source and a table with long names get an alias`() {
        write("import/Sales.import.json", REPORT)

        assertEquals(0, run("load", "add", "--source", "the-old-application-of-company"), out.toString())

        val mapping = JsonMapper.builder().build().readTree(read("load/mapping.json"))
        assertEquals(listOf("ord"), mapping["entities"].map { it["alias"].asString() }.distinct())
    }

    @Test
    fun `tables named in another language get a names file to fill in, which is read back`() {
        val foreign =
            REPORT
                .replace("\"name\": \"Order\"", "\"name\": \"Objednavka\"")
                .replace("\"name\": \"OrderLine\"", "\"name\": \"Polozka\"")
        write("import/Sales.import.json", foreign)

        assertEquals(0, run("load", "add", "--source", "oldshop"), out.toString())

        assertFalse(root.resolve("load/mapping.json").exists())
        val names = mapper.readTree(read("load/names.json"))
        assertEquals("?", names["tables"]["orders"]["entity"].asString())
        assertEquals("Number", names["tables"]["orders"]["columns"]["number"]["readAs"].asString())
        write(
            "names.json",
            """{"tables": {"orders": {"entity": "Order", "columns": {
               "number": {"property": "number"}, "placed_on": {"property": "placedOn"}}}}}""",
        )

        assertEquals(0, run("load", "add", "--source", "oldshop", "--describe", "names.json"), out.toString())

        val mapping = mapper.readTree(read("load/mapping.json"))
        assertEquals(listOf("Sales.Order"), ids(mapping["entities"], "target"))
    }

    @Test
    fun `tables of one name in two modules are named and decided apart`() {
        val foreign = REPORT.replace("\"name\": \"Order\"", "\"name\": \"Objednavka\"")
        write("import/Sales.import.json", foreign)
        write("import/Shop.import.json", foreign.replace("\"module\": \"Sales\"", "\"module\": \"Shop\""))

        assertEquals(0, run("load", "add", "--source", "oldshop"), out.toString())

        val tables = mapper.readTree(read("load/names.json"))["tables"]
        assertEquals("?", tables["Sales.orders"]["entity"].asString())
        assertEquals("?", tables["Shop.orders"]["entity"].asString())
        assertNull(tables["orders"])
        root.resolve("load/mapping.json").deleteIfExists()
        write(
            "names.json",
            """{"tables": {
               "Shop.orders": {"entity": "Order", "columns": {"number": {"property": "number"}, "nope": {"property": "x"}}},
               "Gone.orders": {"entity": "Order"}, "invoices": {"entity": "Order"}}}""",
        )
        out.reset()

        assertEquals(0, run("load", "add", "--source", "oldshop", "--describe", "names.json"), out.toString())

        val entries = mapper.readTree(read("load/mapping.json"))["entities"]
        assertEquals(1, ids(entries, "target").count { it == "Sales.Order" })
        val said = out.toString()
        assertTrue("no table invoices" in said, said)
        assertTrue("no table Gone.orders" in said, said)
        assertTrue("Shop.orders has no column nope" in said, said)
    }

    @Test
    fun `a reference goes to the table of its own report when another report has one of the name`() {
        write("import/Sales.import.json", REPORT)
        write(
            "import/Shop.import.json",
            """{ "formatVersion": 1, "module": "Shop", "database": "postgresql", "schema": "public",
              "entities": [ { "name": "OrderLine", "plural": "OrderLines", "root": "orders" } ],
              "tables": [ { "table": "orders", "decision": "import", "key": { "column": "id" },
                "columns": [ { "column": "id", "use": "key" }, { "column": "amount", "property": "Amount" } ] } ] }""",
        )

        assertEquals(0, run("load", "add"), out.toString())

        val entries = mapper.readTree(read("load/mapping.json"))["entities"]
        val refs =
            (0 until entries.size()).mapNotNull {
                entries[it]["fields"]["orderId"]?.get("ref")?.asString()
            }
        assertEquals(listOf("Sales.Order"), refs)
    }

    @Test
    fun `a table of one name is named with its module also where it is no entity's root`() {
        val foreign = REPORT.replace("\"name\": \"Order\"", "\"name\": \"Objednavka\"")
        write("import/Sales.import.json", foreign)
        write(
            "import/Shop.import.json",
            """{ "formatVersion": 1, "module": "Shop", "database": "postgresql", "schema": "shop", "entities": [],
              "tables": [ { "table": "orders", "decision": "import", "key": { "column": "id" }, "columns": [] } ] }""",
        )

        assertEquals(0, run("load", "add"), out.toString())

        val tables = mapper.readTree(read("load/names.json"))["tables"]
        assertEquals("?", tables["Sales.orders"]["entity"].asString())
        assertNull(tables["orders"])
    }

    @Test
    fun `a code that a names file leaves open is no name`() {
        write("import/Sales.import.json", REPORT)
        write(
            "names.json",
            """{"tables": {"orders": {"columns": {"state": {"codes": {"1": "?"}}}}}}""",
        )

        assertEquals(0, run("load", "add", "--describe", "names.json"), out.toString())

        val entries = mapper.readTree(read("load/mapping.json"))["entities"]
        val order = (0 until entries.size()).map { entries[it] }.single { it["target"].asString() == "Sales.Order" }
        val map = order["fields"]["state"]["map"]
        // The report's name for 1 stays.
        assertEquals("Open", map["1"].asString())
        assertFalse("?" in map.toString(), map.toString())
    }

    @Test
    fun `a column that one module's table lacks is told for that module`() {
        write("import/Sales.import.json", REPORT)
        write(
            "import/Shop.import.json",
            """{ "formatVersion": 1, "module": "Shop", "database": "postgresql", "schema": "shop", "entities": [],
              "tables": [ { "table": "orders", "decision": "import", "key": { "column": "id" },
                "columns": [ { "column": "id", "use": "key" } ] } ] }""",
        )
        write("names.json", """{"tables": {"orders": {"columns": {"number": {"property": "number"}}}}}""")

        assertEquals(0, run("load", "add", "--describe", "names.json"), out.toString())

        assertTrue("orders has no column number in the report of Shop" in out.toString(), out.toString())
        assertFalse("in the report of Sales" in out.toString(), out.toString())
    }

    @Test
    fun `a names file that a person removed is not proposed again where no table matches`() {
        write(
            "import/Sales.import.json",
            REPORT
                .replace("\"name\": \"Order\"", "\"name\": \"Objednavka\"")
                .replace("\"name\": \"OrderLine\"", "\"name\": \"Polozka\""),
        )
        assertEquals(0, run("load", "add"), out.toString())
        root.resolve("load/names.json").toFile().delete()

        assertEquals(1, run("load", "add"), out.toString())

        assertFalse(root.resolve("load/names.json").exists())
    }

    @Test
    fun `a names file that a person removed is not proposed again beside the load project`() {
        write("import/Sales.import.json", REPORT)
        assertEquals(0, run("load", "add"), out.toString())
        assertTrue(root.resolve("load/names.json").exists())
        root.resolve("load/names.json").toFile().delete()
        out.reset()

        assertEquals(0, run("load", "add"), out.toString())

        assertFalse(root.resolve("load/names.json").exists())
        assertFalse("names of no entity" in out.toString(), out.toString())
    }

    @Test
    fun `nothing is proposed after a step that failed`() {
        write("import/Sales.import.json", REPORT)
        write("gradle/libs.versions.toml", "")

        assertEquals(1, run("load", "add"), out.toString())

        assertFalse(root.resolve("load/names.json").exists())
        assertFalse(root.resolve("load/added.txt").exists())
        assertFalse("names of no entity" in out.toString(), out.toString())
    }

    @Test
    fun `the load project and its mapping come from the report and every gap is listed`() {
        write("import/Sales.import.json", REPORT)

        assertEquals(0, run("load", "add", "--source", "oldshop"), out.toString())

        val mapping = mapper.readTree(read("load/mapping.json"))
        val entities = mapping["entities"]
        assertEquals("oldshop", mapping["source"].asString())
        // The order before its lines, whatever the report's order is.
        assertEquals(listOf("Sales.Order", "Sales.OrderLine"), ids(entities, "target"))
        assertEquals("Open", entities[0]["fields"]["state"]["map"]["1"].asString())
        assertEquals("Sales.Order", entities[1]["fields"]["orderId"]["ref"].asString())
        assertEquals(listOf("orders.portal_password"), texts(mapping["secretColumns"]))
        assertEquals(listOf("Sales.Order count", "Sales.OrderLine count", "Sales.OrderLine amount"), ids(mapping["checks"], "id"))

        val gaps = read("load/gaps.md")
        assertTrue("table audit_note: the application has no entity AuditNote" in gaps, gaps)
        assertTrue("table sessions is not loaded: the report skips it (technical)." in gaps, gaps)
        assertTrue("column orders.fax is not loaded" in gaps, gaps)
        assertTrue("Sales.Order.note has no column." in gaps, gaps)
        assertTrue("orders.portal_password is a secret" in gaps, gaps)
        assertTrue("timeZone" in gaps, gaps)

        val writers = read("loader/src/main/kotlin/com/example/acme/load/LoadWriters.kt")
        assertTrue("fun orderLineLoadWriter(useCase: com.example.acme.sales.application.OrderLines)" in writers, writers)
        assertTrue("module = \"sales\"," in writers, writers)
        assertTrue("recordType = com.example.acme.sales.infrastructure.OrderRow::class," in writers, writers)
        assertTrue("update = { request, record ->" in writers, writers)
        assertFalse("delete = {" in writers || "validate = {" in writers, writers)
        assertTrue("val amount: BigDecimal,\n" in writers && "val note: String?,\n" in writers, writers)
        assertTrue("put(\"placedOn\", placedOn.toString())" in writers, writers)
        val main = read("loader/src/main/kotlin/com/example/acme/load/LoadMain.kt")
        assertTrue("LoadProgram.run(args, AcmeApplication::class.java, LoadWriters::class.java)" in main, main)
        assertTrue("implementation(project(\":modules:sales:sales\"))" in read("loader/build.gradle.kts"))
        assertTrue("include(\":loader\")" in read("settings.gradle.kts"))
        assertTrue("eolent-kernel-load = " in read("gradle/libs.versions.toml"))
        assertTrue("load/load-key.env" in read(".gitignore"))

        // The key is in its file only.
        val line = read("load/load-key.env").trim()
        assertTrue(line.startsWith("EOLENT_LOAD_KEY="), "the key file names the variable")
        val key = line.removePrefix("EOLENT_LOAD_KEY=")
        assertEquals(32, Base64.getDecoder().decode(key).size)
        assertFalse(key in out.toString(), "the key is printed")
        if ("posix" in FileSystems.getDefault().supportedFileAttributeViews()) {
            val permissions = Files.getPosixFilePermissions(root.resolve("load/load-key.env"))
            assertEquals("rw-------", PosixFilePermissions.toString(permissions))
        }
    }

    @Test
    fun `a repeat keeps what a person changed and a dry run writes nothing`() {
        write("import/Sales.import.json", REPORT)
        val settings = read("settings.gradle.kts")

        assertEquals(0, run("load", "add", "--dry-run"), out.toString())
        assertFalse(root.resolve("load").exists())
        assertFalse(root.resolve("loader").exists())
        assertEquals(settings, read("settings.gradle.kts"))

        assertEquals(0, run("load", "add"))
        val key = read("load/load-key.env")
        val changed = read("settings.gradle.kts")
        write("load/mapping.json", "mine")
        assertEquals(0, run("load", "add"))

        assertEquals("mine", read("load/mapping.json"))
        assertEquals(key, read("load/load-key.env"))
        assertEquals(changed, read("settings.gradle.kts"))
        assertTrue(commands.isEmpty(), commands.toString())
    }

    @Test
    fun `a description file alone names the tables and what it cannot say is a gap`() {
        write(
            "names.json",
            """{ "tables": { "bestellung": { "entity": "Order", "columns": { "nummer": { "property": "Number" } } } } }""",
        )

        assertEquals(0, run("load", "add", "--describe", "names.json"), out.toString())

        assertTrue("\"nummer\"" in read("load/mapping.json"))
        val gaps = read("load/gaps.md")
        assertTrue("\"id\" is assumed" in gaps, gaps)
        assertTrue("Sales.Order.placedOn has no column and the create requires it" in gaps, gaps)
    }

    @Test
    fun `an entity the load cannot use is named with the reason`() {
        write("import/Sales.import.json", REPORT)
        entity("OrderLine", "OrderLines", """{"name":"amount","type":"decimal","required":true}""", create = "")
        write("modules/sales/entities/AuditNote.json", "not JSON")

        assertEquals(0, run("load", "add"), out.toString())

        val gaps = read("load/gaps.md")
        assertTrue("table order_line: sales.OrderLine cannot be loaded: there is no create in OrderLines.kt" in gaps, gaps)
        assertTrue("table audit_note: sales.AuditNote cannot be loaded: the definition of AuditNote is not JSON" in gaps, gaps)
        assertFalse("has no entity" in gaps, gaps)
    }

    @Test
    fun `codes for a field of fixed values are drafted as a map and listed as gaps`() {
        val values = """"type":"string","required":true,"values":["Open","Paid"]"""
        entity(
            "Order",
            "Orders",
            """{"name":"state",$values}, {"name":"priority",$values}, {"name":"channel",$values}, {"name":"kind",$values},
               {"name":"done",$values}""",
        )
        write(
            "import/Sales.import.json",
            """
            { "module": "Sales", "schema": "public", "entities": [ { "name": "Order", "root": "orders" } ],
              "tables": [ { "table": "orders", "decision": "import", "key": { "column": "id" }, "columns": [
                { "column": "state", "type": "int", "codes": [ { "value": "1", "name": "Open" }, { "value": "2", "name": null } ] },
                { "column": "priority", "type": "int" },
                { "column": "channel", "type": "string" },
                { "column": "kind", "type": "string", "codes": [ { "value": "Paid" }, { "value": "x", "name": "Void" } ] },
                { "column": "done", "type": "string", "codes": [ { "value": "o", "name": "Open" } ] } ] } ] }
            """,
        )

        assertEquals(0, run("load", "add"), out.toString())

        val fields = mapper.readTree(read("load/mapping.json"))["entities"][0]["fields"]
        assertEquals("""{"1":"Open","2":"?"}""", fields["state"]["map"].toString())
        assertEquals("""{"?":"?"}""", fields["priority"]["map"].toString())
        assertEquals("""{"Open":"Open","Paid":"Paid"}""", fields["channel"]["map"].toString())
        assertEquals("""{"Paid":"Paid","x":"Void"}""", fields["kind"]["map"].toString())
        assertEquals("""{"o":"Open"}""", fields["done"]["map"].toString())
        val gaps = read("load/gaps.md").lines().filter { it.startsWith("- column ") }
        assertEquals(
            listOf(
                "- column orders.state holds codes and Sales.Order.state takes only Open, Paid: fill in each \"?\" of its " +
                    "\"map\" with one of these.",
                "- column orders.priority holds numbers and Sales.Order.priority takes only Open, Paid: no codes were read, " +
                    "so replace the \"?\" of its \"map\" by an entry for each old value.",
                "- column orders.channel goes into Sales.Order.channel, which takes only Open, Paid, and no codes were read: " +
                    "its \"map\" passes these values as they are; add every other old value to it.",
                "- column orders.kind: its codes are named Void, which Sales.Order.kind does not take (it takes only Open, " +
                    "Paid): change them in its \"map\".",
            ),
            gaps,
        )
    }

    @Test
    fun `without a description it says how to make one`() {
        assertEquals(1, run("load", "add"))

        assertTrue("eolent db import" in out.toString(), out.toString())
    }

    @Test
    fun `the load commands are those of the load project`() {
        assertEquals(1, run("load", "plan"))
        assertTrue("eolent load add" in out.toString(), out.toString())
        write("loader/build.gradle.kts", "")

        assertEquals(0, run("load", "run", "--overwrite", "Sales.Order", "--dry-run", "--json"), out.toString())

        assertEquals(listOf(":loader:installDist", "-q"), commands[0].drop(1))
        assertTrue(commands[1].first().replace('\\', '/').contains("loader/build/install/loader/bin/loader"), commands[1].toString())
        assertEquals(listOf("run", "--overwrite", "Sales.Order", "--dry-run", "--json"), commands[1].drop(1))
        exit = 1
        assertEquals(1, run("load", "check"))
        assertEquals(2, run("load", "unknown"))
    }
}
