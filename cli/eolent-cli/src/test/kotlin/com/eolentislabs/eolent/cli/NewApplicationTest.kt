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

/**
 * `eolent new` as a user runs it: through the launcher, so the jar knows its pin. The command-line checks that come
 * before the pin (name, options) run in process.
 */
class NewApplicationTest {
    private val version = System.getProperty("eolent.cli.version")
    private val jar = Path.of(System.getProperty("eolent.cli.jar"))
    private val work = Files.createTempDirectory("eolent-new-test")
    private val repository = work.resolve("repository")
    private val pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(jar)))
    private val mapper = JsonMapper.builder().build()

    init {
        val folder = repository.resolve("com/eolentislabs/eolent/eolent-cli/$version").createDirectories()
        Files.copy(jar, folder.resolve("eolent-cli-$version.jar"))
    }

    @AfterTest
    fun clean() {
        work.toFile().deleteRecursively()
    }

    private fun launcher(): Path {
        val source = Path.of(System.getProperty("eolent.launcher.source")).readText()
        val text = TemplateEngine(mapOf("Version" to version, "Sha256" to pin)).render(source)
        return work
            .resolve("launcher")
            .createDirectories()
            .resolve("Eolent.java")
            .also { it.writeText(text) }
    }

    private fun eolent(
        folder: Path,
        vararg args: String,
    ): Pair<Int, JsonNode> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val command =
            listOf(java, "-Duser.home=${work.resolve("home")}", "-Deolent.repository=${repository.toUri()}", launcher().toString()) +
                args + "--json"
        val out = work.resolve("out.json")
        val process =
            ProcessBuilder(command)
                .directory(folder.toFile())
                .redirectOutput(out.toFile())
                .redirectError(work.resolve("err.txt").toFile())
                .start()
        check(process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "eolent did not finish" }
        return process.exitValue() to mapper.readTree(out.readText())
    }

    private fun statuses(report: JsonNode) = (0 until report["steps"].size()).map { report["steps"][it]["status"].asString() }.toSet()

    @Test
    fun `the tests of a new application have no database but their own`() {
        for (database in listOf("postgresql", "mysql")) {
            val folder = work.resolve(database).createDirectories()
            val (code, report) = eolent(folder, "new", "Tickets", "--database", database)
            assertEquals(0, code, report.toString())
            // Where a test that gives no database would go: nowhere, in every profile that names one.
            val scheme = if (database == "mysql") "mysql" else "postgresql"
            for (name in listOf("application", "application-dev", "application-local-idp")) {
                val settings = folder.resolve("Tickets/src/test/resources/config/$name.properties").readText()
                assertTrue("spring.datasource.url=jdbc:$scheme://no-test-database-given.invalid/tickets" in settings, settings)
            }
        }
    }

    @Test
    fun `every generated test that starts the application gives it a database`() {
        val templates = Path.of("src/main/templates")
        val tests =
            Files.walk(templates).use { files ->
                files
                    .filter { it.toString().endsWith(".kt.tmpl") && "src/test/" in it.toString().replace('\\', '/') }
                    .filter { "@SpringBootTest" in it.readText() }
                    .toList()
            }
        assertTrue(tests.size > 1, "no generated tests found in $templates")
        for (test in tests) {
            assertTrue("@DynamicPropertySource" in test.readText(), "$test gives its application no database")
        }
    }

    @Test
    fun `writes an application with the launcher pinned to the jar that ran`() {
        val (code, report) = eolent(work, "new", "Tickets")
        assertEquals(0, code, report.toString())
        val app = work.resolve("Tickets")
        val launcher = app.resolve("eolent/Eolent.java").readText()
        assertTrue(launcher.contains("VERSION = \"$version\""))
        assertTrue(launcher.contains("SHA256 = \"$pin\""))
        val marker = mapper.readTree(app.resolve("eolent.json").readText())
        assertEquals("kotlin", marker["stack"].asString())
        assertEquals(version, marker["eolentVersion"].asString())
        assertTrue(app.resolve("src/main/kotlin/com/example/tickets/TicketsApplication.kt").exists())
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/TicketsApplicationTest.kt").exists())
        assertTrue(app.resolve(".gitignore").exists())
        assertTrue(app.resolve("gradlew").toFile().canExecute())
        assertTrue(app.resolve("gradle/libs.versions.toml").readText().contains("eolent-kernel-data-postgresql"))
        assertFalse(app.resolve("build.gradle.kts").readText().contains("mysql-connector-j"))
        assertFalse(app.resolve("build.gradle.kts").readText().contains("{{"), "every placeholder is filled")
        // `check` refuses eolent-kernel-http in an application layer (hub plan collection-actions-and-failure-kinds, decision 6).
        val build = app.resolve("build.gradle.kts").readText()
        assertTrue("name.endsWith(\"-application\")" in build && "it.name == \"eolent-kernel-http\"" in build, build)
        assertTrue("tasks.named(\"check\") { dependsOn(eolentLayers) }" in build, build)
        // The development database's port comes from DB_PORT, on loopback only, so a second application on the machine can take
        // another port instead of using the database that already answers on 5432.
        assertTrue(app.resolve("compose.yaml").readText().contains("ports: [\"127.0.0.1:\${DB_PORT:-5432}:5432\"]"))
        assertTrue(
            app
                .resolve("src/main/resources/application.properties")
                .readText()
                .contains("jdbc:postgresql://localhost:\${DB_PORT:5432}/tickets"),
        )
        val server = mapper.readTree(app.resolve(".mcp.json").readText())["mcpServers"]["eolent"]
        assertEquals("stdio", server["type"].asString(), "the type that Cursor requires and the other clients accept")
        // Codex reads at most 32 KiB of AGENTS.md files together (the root's and the folder's own); the root stays within 22 KiB.
        assertTrue(Files.size(app.resolve("AGENTS.md")) <= ROOT_GUIDE_LIMIT, "the application's AGENTS.md is over 22 KiB")
    }

    @Test
    fun `an application is single unless --tenancy multi says otherwise`() {
        assertEquals(0, eolent(work, "new", "Solo").first)
        val solo = work.resolve("Solo")
        assertEquals("single", mapper.readTree(solo.resolve("eolent.json").readText())["tenancy"].asString())
        val properties = solo.resolve("src/main/resources/application.properties").readText()
        assertTrue(properties.contains("eolent.tenancy.mode=single"))
        val id = Regex("eolent.tenancy.built-in-tenant-id=([0-9a-f-]{36})").find(properties)!!.groupValues[1]
        assertTrue(id != "00000000-0000-0000-0000-000000000000")
        assertTrue(properties.contains("eolent.tenancy.built-in-tenant-name=Solo"))
        // The development tenant is the built-in one, the one administrator has no tenant of his own, and nothing is multi.
        assertTrue(solo.resolve("src/main/kotlin/com/example/solo/DevTokens.kt").readText().contains("const val TENANT = \"$id\""))
        val dev = solo.resolve("src/main/resources/application-dev.properties").readText()
        assertFalse(dev.contains("eolent.tenants."))
        assertFalse(dev.contains("tenant-id"))
        assertFalse(solo.resolve("build.gradle.kts").readText().contains("eolent.tenants"))
        assertTrue(solo.resolve("deploy/.env.example").readText().contains("EOLENT_IDENTITY_BOOTSTRAP_TENANT_ADMINISTRATORS_0"))
        assertFalse(solo.resolve("deploy/.env.example").readText().contains("HOST_OPERATORS"))
        assertTrue(solo.resolve("deploy/restore-drill.sh").readText().contains("eolent_identity_role"))
        assertFalse(solo.resolve("deploy/restore-drill.sh").readText().contains("eolent_tenant\""))

        assertEquals(0, eolent(work, "new", "Saas", "--tenancy", "multi").first)
        val saas = work.resolve("Saas")
        assertEquals("multi", mapper.readTree(saas.resolve("eolent.json").readText())["tenancy"].asString())
        assertFalse(saas.resolve("src/main/resources/application.properties").readText().contains("eolent.tenancy"))
        assertTrue(saas.resolve("src/main/resources/application-dev.properties").readText().contains("eolent.tenants.seed[1].id="))
        assertTrue(saas.resolve("build.gradle.kts").readText().contains("libs.eolent.tenants"))
        assertTrue(saas.resolve("deploy/.env.example").readText().contains("HOST_OPERATORS"))
        for (app in listOf(solo, saas)) {
            Files.walk(app).use { files ->
                files.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".tmpl") }.forEach { error("unrendered $it") }
            }
        }
    }

    @Test
    fun `a repeated run of a single application writes the same built-in tenant`() {
        val app = work.resolve("Solo").createDirectories()
        eolent(app, "new", "Solo", "--here")
        val (code, report) = eolent(app, "new", "Solo", "--here")
        assertEquals(0, code, report.toString())
        assertEquals(setOf("skipped"), statuses(report))
    }

    @Test
    fun `a repeated run skips every file and keeps the development keys`() {
        val app = work.resolve("Tickets").createDirectories()
        eolent(app, "new", "Tickets", "--here")
        val keys = app.resolve("src/main/resources/application-dev.properties").readText()
        val (code, report) = eolent(app, "new", "Tickets", "--here")
        assertEquals(0, code, report.toString())
        assertEquals(setOf("skipped"), statuses(report))
        assertEquals(keys, app.resolve("src/main/resources/application-dev.properties").readText())
    }

    @Test
    fun `a file with other content stops the command before anything is written`() {
        val app = work.resolve("Tickets").createDirectories()
        eolent(app, "new", "Tickets", "--here")
        app.resolve("README.md").writeText("mine")
        Files.delete(app.resolve("CLAUDE.md"))
        val (code, report) = eolent(app, "new", "Tickets", "--here")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("nothing was written"))
        assertEquals("mine", app.resolve("README.md").readText())
        assertFalse(app.resolve("CLAUDE.md").exists(), "a missing file is not written when another one conflicts")
    }

    @Test
    fun `--here refuses a folder with files of its own`() {
        val app = work.resolve("Tickets").createDirectories()
        app.resolve("notes.txt").writeText("mine")
        val (code, report) = eolent(app, "new", "Tickets", "--here")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("notes.txt"))
        assertFalse(app.resolve("build.gradle.kts").exists())
    }

    @Test
    fun `without --here an existing Name folder with files of its own is refused, and a repeat is skipped`() {
        work
            .resolve("Tickets/src/main/kotlin")
            .createDirectories()
            .resolve("Legacy.kt")
            .writeText("class Legacy")
        val (code, report) = eolent(work, "new", "Tickets")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("src/main/kotlin/Legacy.kt"))
        assertFalse(work.resolve("Tickets/build.gradle.kts").exists())
        Files.delete(work.resolve("Tickets/src/main/kotlin/Legacy.kt"))
        assertEquals(0, eolent(work, "new", "Tickets").first)
        val (again, repeat) = eolent(work, "new", "Tickets")
        assertEquals(0, again)
        assertEquals(setOf("skipped"), statuses(repeat))
    }

    @Test
    fun `a hidden folder below src is not exempt`() {
        val app = work.resolve("Tickets").createDirectories()
        app
            .resolve("src/main/kotlin/.scratch")
            .createDirectories()
            .resolve("Legacy.kt")
            .writeText("class Legacy")
        val (code, report) = eolent(app, "new", "Tickets", "--here")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("src/main/kotlin/.scratch/Legacy.kt"))
    }

    @Test
    fun `--here refuses a file of one's own inside a folder the template also writes`() {
        val app = work.resolve("Tickets").createDirectories()
        app
            .resolve("src/main/kotlin")
            .createDirectories()
            .resolve("Legacy.kt")
            .writeText("class Legacy")
        val (code, report) = eolent(app, "new", "Tickets", "--here")
        assertEquals(1, code)
        assertTrue(report["error"].asString().contains("src/main/kotlin/Legacy.kt"))
        assertFalse(app.resolve("build.gradle.kts").exists())
    }

    @Test
    fun `MySQL brings the application's own driver and the MySQL data artifact`() {
        val (code, _) = eolent(work, "new", "Shop", "--database", "mysql", "--package", "eu.example.shop")
        assertEquals(0, code)
        val app = work.resolve("Shop")
        assertTrue(app.resolve("build.gradle.kts").readText().contains("runtimeOnly(\"com.mysql:mysql-connector-j\")"))
        assertTrue(app.resolve("gradle/libs.versions.toml").readText().contains("eolent-kernel-data-mysql"))
        assertTrue(app.resolve("src/main/kotlin/eu/example/shop/ShopApplication.kt").exists())
        assertTrue(app.resolve("compose.yaml").readText().contains("mysql:9.7"))
        assertTrue(app.resolve("compose.yaml").readText().contains("ports: [\"127.0.0.1:\${DB_PORT:-3306}:3306\"]"))
        for (profile in listOf("application.properties", "application-dev.properties", "application-local-idp.properties")) {
            assertTrue(app.resolve("src/main/resources/$profile").readText().contains("localhost:\${DB_PORT:3306}/shop"), profile)
        }
    }

    @Test
    fun `--dry-run lists the files and writes none`() {
        val (code, report) = eolent(work, "new", "Tickets", "--dry-run")
        assertEquals(0, code)
        assertEquals(setOf("planned"), statuses(report))
        assertFalse(work.resolve("Tickets").exists())
    }

    @Test
    fun `wrong names and options are refused before anything else`() {
        fun inProcess(vararg words: String): Int =
            CliApp(PrintStream(ByteArrayOutputStream()), PrintStream(ByteArrayOutputStream())).run(words.toList(), work)
        assertEquals(1, inProcess("new"))
        assertEquals(1, inProcess("new", "tickets"))
        assertEquals(1, inProcess("new", "Tickets", "--database", "oracle"))
        assertEquals(1, inProcess("new", "Tickets", "--tenancy", "several"))
        assertEquals(1, inProcess("new", "Tickets", "--package", "Com.Example"))
        assertEquals(2, inProcess("new", "Tickets", "--database"))
        assertEquals(2, inProcess("new", "Tickets", "--database", "--json"))
        assertEquals(1, inProcess("new", "Tickets", "--package", "com.example.fun"))
        assertEquals(1, inProcess("new", "Tickets", "--package", "java.tickets"))
    }

    @Test
    fun `a jar not started by the launcher writes nothing`() {
        val out = ByteArrayOutputStream()
        val code = CliApp(PrintStream(out), PrintStream(ByteArrayOutputStream())).run(listOf("new", "Tickets", "--json"), work)
        assertEquals(1, code)
        assertTrue(mapper.readTree(out.toString())["error"].asString().contains("started by the Eolent launcher"))
        assertFalse(work.resolve("Tickets").exists())
    }

    private companion object {
        const val TIMEOUT_SECONDS = 60L
        const val ROOT_GUIDE_LIMIT = 22L * 1024
    }
}
