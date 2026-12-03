package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `eolent module add` in an application that `eolent new` made, both through the launcher. */
class ModuleAddTest {
    private val version = System.getProperty("eolent.cli.version")
    private val jar = Path.of(System.getProperty("eolent.cli.jar"))
    private val work = Files.createTempDirectory("eolent-module-test")
    private val repository = work.resolve("repository")
    private val pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)))
    private val mapper = JsonMapper.builder().build()
    private val app = work.resolve("Tickets")

    init {
        val folder = repository.resolve("com/eolentislabs/eolent/eolent-cli/$version").createDirectories()
        Files.copy(jar, folder.resolve("eolent-cli-$version.jar"))
        val source = Path.of(System.getProperty("eolent.launcher.source")).readText()
        val launcher = TemplateEngine(mapOf("Version" to version, "Sha256" to pin)).render(source)
        work
            .resolve("launcher")
            .createDirectories()
            .resolve("Eolent.java")
            .writeText(launcher)
        check(eolent(work, "new", "Tickets").first == 0) { "eolent new failed" }
    }

    @AfterTest
    fun clean() {
        work.toFile().deleteRecursively()
    }

    private fun eolent(
        folder: Path,
        vararg args: String,
    ): Pair<Int, JsonNode> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val launcher = work.resolve("launcher/Eolent.java").toString()
        val command =
            listOf(java, "-Duser.home=${work.resolve("home")}", "-Deolent.repository=${repository.toUri()}", launcher) + args + "--json"
        val out = work.resolve("out.json")
        val process =
            ProcessBuilder(
                command,
            ).directory(folder.toFile()).redirectOutput(out.toFile()).redirectError(work.resolve("err.txt").toFile()).start()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "eolent did not finish" }
        return process.exitValue() to mapper.readTree(out.readText())
    }

    private fun statuses(report: JsonNode) = (0 until report["steps"].size()).map { report["steps"][it]["status"].asString() }.toSet()

    @Test
    fun `writes the five layers, the migration for both databases and the test, and wires the module in`() {
        val (code, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(0, code, report.toString())
        for (layer in listOf("domain", "contracts", "application", "infrastructure", "api")) {
            assertTrue(app.resolve("modules/tracker/tracker-$layer/build.gradle.kts").exists(), layer)
        }
        assertTrue(app.resolve("modules/tracker/tracker/build.gradle.kts").exists())
        val manifest =
            mapper.readTree(
                app.resolve("modules/tracker/tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json").readText(),
            )
        assertEquals("trackerTicketsCreate", manifest["operations"][1]["operationId"].asString())
        assertEquals("/api/v1/tickets/{ticketId}", manifest["operations"][2]["path"].asString())
        assertTrue(app.resolve("src/main/resources/db/migration/postgresql/V1__tracker_ticket.sql").exists())
        assertTrue(app.resolve("src/main/resources/db/migration/mysql/V1__tracker_ticket.sql").exists())
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/TicketsApiTest.kt").exists())
        assertTrue(app.resolve("settings.gradle.kts").readText().contains("include(\":modules:tracker:tracker-api\")"))
        assertTrue(app.resolve("build.gradle.kts").readText().contains("implementation(project(\":modules:tracker:tracker\"))"))
        val sources =
            Files.walk(app.resolve("modules")).use { files ->
                files.filter { Files.isRegularFile(it) }.map { it.readText() }.toList()
            }
        assertFalse(sources.any { "{{" in it }, "every placeholder is filled")
    }

    @Test
    fun `a repeat skips everything, and a second module takes the next migration version`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        val (again, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(0, again)
        assertEquals(setOf("skipped"), statuses(report))
        val (code, _) = eolent(app, "module", "add", "TimeTracking", "--entity", "WorkItem")
        assertEquals(0, code)
        assertTrue(app.resolve("src/main/resources/db/migration/postgresql/V2__time_tracking_work_item.sql").exists())
        val manifest =
            app
                .resolve(
                    "modules/time-tracking/time-tracking-api/src/main/resources/META-INF/eolent/modules/time-tracking/module.json",
                ).readText()
        assertTrue(manifest.contains("\"timeTrackingWorkItemsList\""))
        assertTrue(manifest.contains("\"/api/v1/work-items\""))
        assertEquals(
            2,
            app
                .resolve("build.gradle.kts")
                .readText()
                .lines()
                .count { it.contains("implementation(project(\":modules:") },
        )
    }

    @Test
    fun `a changed file stops the command before anything is written`() {
        eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        val domain = app.resolve("modules/tracker/tracker-domain/build.gradle.kts")
        domain.writeText("mine")
        Files.delete(app.resolve("modules/tracker/tracker-api/build.gradle.kts"))
        val (code, report) = eolent(app, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("nothing was written"))
        assertFalse(app.resolve("modules/tracker/tracker-api/build.gradle.kts").exists())
    }

    @Test
    fun `outside an application, or without an entity, nothing happens`() {
        val (outside, report) = eolent(work, "module", "add", "Tracker", "--entity", "Ticket")
        assertEquals(1, outside)
        assertTrue(report["error"].asString().contains("not a Kotlin application"))

        fun inProcess(vararg words: String): Int =
            CliApp(PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())).run(words.toList(), app)
        assertEquals(1, inProcess("module", "add", "Tracker"))
        assertEquals(1, inProcess("module", "add", "tracker", "--entity", "Ticket"))
        assertEquals(2, inProcess("module", "remove", "Tracker"))
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
    }
}
