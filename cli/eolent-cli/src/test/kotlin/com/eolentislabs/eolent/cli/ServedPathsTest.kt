package com.eolentislabs.eolent.cli

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The check of a new entity's path against the manifests of the application's modules and of its libraries. */
class ServedPathsTest {
    private val app = Files.createTempDirectory("eolent-served-paths")
    private val runs = mutableListOf<List<String>>()
    private var answer = ToolResult(0, "", "")
    private val runner = ToolRunner { command, _ -> answer.also { runs += command } }

    init {
        // Both wrappers: on Windows the check looks for gradlew.bat.
        WRAPPERS.forEach { app.resolve(it).writeText("") }
        manifest("billing", "/api/v1/invoices")
    }

    @AfterTest
    fun clean() {
        app.toFile().deleteRecursively()
    }

    private fun json(
        module: String,
        vararg paths: String,
    ): String = """{"name":"$module","operations":[${paths.joinToString { "{\"path\":\"$it\"}" }}]}"""

    private fun manifest(
        module: String,
        vararg paths: String,
    ): Path {
        val folder = app.resolve("modules/$module/$module-api/src/main/resources/META-INF/eolent/modules/$module").createDirectories()
        return folder.resolve("module.json").also { it.writeText(json(module, *paths)) }
    }

    private fun library(
        module: String,
        vararg paths: String,
    ): Path {
        val jar = app.resolve("$module-api.jar")
        ZipOutputStream(Files.newOutputStream(jar)).use { zip ->
            zip.putNextEntry(ZipEntry("META-INF/eolent/modules/$module/module.json"))
            zip.write(json(module, *paths).toByteArray())
            zip.closeEntry()
        }
        return jar
    }

    private fun check(
        segment: String,
        dryRun: Boolean = false,
        environment: Map<String, String> = emptyMap(),
    ) = ServedPaths(app, runner, environment).check(segment, dryRun)

    @Test
    fun `a path of a module of the sources is refused`() {
        manifest("stock", "/api/v1/units/{unitId}")

        val problem = check("units").problem.orEmpty()

        assertContains(problem, "/api/v1/units/{unitId} is already served by the module stock (modules/stock/")
        assertContains(problem, "--plural MyUnits")
        assertContains(problem, "nothing was written")
        assertContains(check("invoices").problem.orEmpty(), "by the module billing")
        assertNull(check("orders").problem)
    }

    @Test
    fun `an action or a sub-resource of another path does not take a path`() {
        manifest("stock", "/api/v1/stock/units", "/api/v1/stock-units", "/api/v1/units-of-measure")

        assertNull(check("units").problem)
    }

    @Test
    fun `a path of an installed library is refused`() {
        answer = ToolResult(0, "eolent-library: ${library("invoicing", "/api/v1/products")}\n", "")

        val problem = check("products").problem.orEmpty()

        assertContains(problem, "by the module invoicing (library invoicing-api.jar)")
        assertContains(runs.single(), "eolentRuntimeClasspath")
    }

    @Test
    fun `libraries that cannot be listed are said, and the sources are still checked`() {
        answer = ToolResult(1, "", "FAILURE: Build failed\n   > Could not resolve com.example:absent:1.0.\n")
        manifest("stock", "/api/v1/units")

        val free = check("orders")
        val taken = check("units")

        assertNull(free.problem)
        assertContains(free.unchecked.orEmpty(), "Could not resolve com.example:absent:1.0.")
        assertTrue(taken.problem != null)
    }

    @Test
    fun `the sources-only setting runs nothing and says nothing`() {
        val sourcesOnly = mapOf(ServedPaths.CHECK to ServedPaths.SOURCES_ONLY)

        assertEquals(ServedPaths.Result(null, null), check("orders", environment = sourcesOnly))
        assertEquals(ServedPaths.Result(null, null), check("orders", dryRun = true, environment = sourcesOnly))
        assertTrue(runs.isEmpty())
    }

    @Test
    fun `a dry run and an application without a wrapper say that the libraries were not read`() {
        assertContains(check("orders", dryRun = true).unchecked.orEmpty(), "a dry run does not list the libraries")
        WRAPPERS.forEach { Files.delete(app.resolve(it)) }
        assertContains(check("orders").unchecked.orEmpty(), "to list the libraries")
        assertTrue(runs.isEmpty())
    }

    @Test
    fun `a wrapper that cannot be started is said, and does not stop the command`() {
        val unchecked = ServedPaths(app, { _, _ -> throw java.io.IOException("Permission denied") }, emptyMap())

        assertContains(unchecked.check("orders", false).unchecked.orEmpty(), "Permission denied")
    }

    private companion object {
        val WRAPPERS = listOf("gradlew", "gradlew.bat")
    }
}
