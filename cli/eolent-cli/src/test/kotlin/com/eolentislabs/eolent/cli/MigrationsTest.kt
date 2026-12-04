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

/** `eolent migrations add|apply`, with the Gradle wrapper replaced by a fake. */
class MigrationsTest {
    private val app = Files.createTempDirectory("eolent-migrations-test")
    private val mapper = JsonMapper.builder().build()
    private val runs = mutableListOf<List<String>>()
    private var gradle = ToolResult(0, "", "")
    private val runner = ToolRunner { command, _ -> gradle.also { runs += command } }

    init {
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        app.resolve("build.gradle.kts").writeText("""tasks.register<JavaExec>("eolentMigrate") { }""")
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

    private fun migration(
        vendor: String,
        file: String,
    ) = app.resolve("src/main/resources/db/migration/$vendor/$file")

    @Test
    fun `add writes an empty pair with the next free version, and a repeat leaves them as they are`() {
        migration("postgresql", "V3__tracker_project.sql").also { it.parent.createDirectories() }.writeText("create table x ();")
        val (dry, planned) = eolent("migrations", "add", "AddTicketNote", "--dry-run")
        assertEquals(0, dry)
        assertEquals(listOf("planned", "planned"), planned["steps"].toList().map { it["status"].asString() })
        assertFalse(migration("mysql", "V4__add_ticket_note.sql").exists(), "a dry run writes nothing")

        val (code, report) = eolent("migrations", "add", "AddTicketNote")
        assertEquals(0, code, report.toString())
        for (vendor in Migrations.VENDORS) {
            assertTrue(migration(vendor, "V4__add_ticket_note.sql").readText().startsWith("-- AddTicketNote, on "))
        }
        migration("postgresql", "V4__add_ticket_note.sql").writeText("alter table x add column note text;")
        Files.delete(migration("mysql", "V4__add_ticket_note.sql"))
        val (again, repeat) = eolent("migrations", "add", "AddTicketNote")
        assertEquals(0, again, repeat.toString())
        assertEquals(listOf("skipped", "done"), repeat["steps"].toList().map { it["status"].asString() })
        assertEquals("alter table x add column note text;", migration("postgresql", "V4__add_ticket_note.sql").readText())
        assertTrue(migration("mysql", "V4__add_ticket_note.sql").exists(), "the missing half is written again")
    }

    @Test
    fun `a version that the other folder already uses stops add before anything is written`() {
        migration("postgresql", "V1__fix.sql").also { it.parent.createDirectories() }.writeText("")
        migration("mysql", "V1__other.sql").also { it.parent.createDirectories() }.writeText("")
        val (code, report) = eolent("migrations", "add", "Fix")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("version 1 is another migration"), report.toString())
    }

    @Test
    fun `a pair whose halves have different versions stops add`() {
        migration("postgresql", "V3__fix.sql").also { it.parent.createDirectories() }.writeText("")
        migration("mysql", "V5__fix.sql").also { it.parent.createDirectories() }.writeText("")
        val (code, report) = eolent("migrations", "add", "Fix")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("V3 in src/main/resources/db/migration/postgresql and V5"), report.toString())
    }

    @Test
    fun `the command line is checked`() {
        assertEquals(2, eolent("migrations").first)
        assertEquals(2, eolent("migrations", "add").first)
        assertEquals(2, eolent("migrations", "add", "add_note").first)
        assertEquals(2, eolent("migrations", "apply", "now").first)
        Files.delete(app.resolve("eolent.json"))
        assertEquals(1, eolent("migrations", "add", "AddNote").first)
    }

    @Test
    fun `apply runs the application's eolentMigrate task and reports its failure`() {
        val (code, report) = eolent("migrations", "apply")
        assertEquals(0, code, report.toString())
        assertTrue(runs.single().first().endsWith("gradlew") || runs.single().first().endsWith("gradlew.bat"))
        assertEquals("eolentMigrate", runs.single()[1])
        val log =
            listOf(
                "2026-12-04T01:29:08.026+01:00 ERROR 1 --- [main] o.f.core.internal.command.DbMigrate      : " +
                    "Migration of schema \"public\" to version \"4 - broken\" failed! Changes successfully rolled back.",
                "\tat org.flywaydb.core.Flyway.migrate(Flyway.java:1)",
                "SQL State  : 42P01",
                "Message    : ERROR: relation \"nope\" does not exist",
                "Location   : db/migration/postgresql/V4__broken.sql (/tmp/app/build/resources/main/db/migration/V4__broken.sql)",
            ).joinToString("\n")
        gradle = ToolResult(1, log, "")
        val (failed, failure) = eolent("migrations", "apply")
        assertEquals(1, failed)
        val expected =
            "Migration of schema \"public\" to version \"4 - broken\" failed! Changes successfully rolled back.; " +
                "ERROR: relation \"nope\" does not exist; db/migration/postgresql/V4__broken.sql"
        assertEquals(expected, failure["steps"][0]["detail"].asString())
        gradle = ToolResult(1, "", "Could not resolve com.eolentislabs.eolent:eolent-kernel-web")
        assertTrue(eolent("migrations", "apply").second["steps"][0]["detail"].asString().contains("Could not resolve"))
        app.resolve("build.gradle.kts").writeText("plugins { }")
        val (old, why) = eolent("migrations", "apply")
        assertEquals(1, old)
        assertTrue(why["error"].asString().contains("no eolentMigrate task"))
        assertEquals(3, runs.size, "nothing runs without the task")
    }
}
