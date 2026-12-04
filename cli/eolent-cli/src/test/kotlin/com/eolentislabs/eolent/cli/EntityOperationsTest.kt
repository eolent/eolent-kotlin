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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** `--delete`, `--delete-permission`, `--no-create` and `--no-update`: the API, the manifest and the definition follow them. */
class EntityOperationsTest {
    private val app = Files.createTempDirectory("eolent-operations-test")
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

    private fun file(path: String) = app.resolve("modules/tracker/$path").readText()

    private val manifest get() = mapper.readTree(file("tracker-api/src/main/resources/META-INF/eolent/modules/tracker/module.json"))

    @Test
    fun `--delete with its own permission and --no-update shape the API, the manifest and the definition`() {
        val (code, report) =
            eolent("module", "add", "Tracker", "--entity", "Comment", "--delete", "--delete-permission", "Moderate", "--no-update")
        assertEquals(0, code, report.toString())
        val operations = manifest["operations"].toList().map { it["operationId"].asString() to it["permission"].asString() }
        val expected =
            listOf(
                "trackerCommentsList" to "Tracker.Comments.Read",
                "trackerCommentsCreate" to "Tracker.Comments.Create",
                "trackerCommentsGet" to "Tracker.Comments.Read",
                "trackerCommentsDelete" to "Tracker.Comments.Moderate",
            )
        assertEquals(expected, operations)
        val permissions = manifest["permissions"].toList().map { it["name"].asString() }
        assertEquals(
            listOf("Tracker.Comments", "Tracker.Comments.Read", "Tracker.Comments.Create", "Tracker.Comments.Moderate"),
            permissions,
        )

        val controller = file("tracker-api/src/main/kotlin/com/example/tickets/tracker/api/CommentsController.kt")
        assertTrue(
            controller.contains("@DeleteMapping") && controller.contains("@EolentOperation(\"trackerCommentsDelete\", ifMatch = true)"),
        )
        assertFalse(controller.contains("PatchMapping"), "no update")
        assertTrue(controller.contains("list, create, get and delete"))
        val contracts = file("tracker-contracts/src/main/kotlin/com/example/tickets/tracker/contracts/CommentsPermissions.kt")
        assertTrue(contracts.contains("const val DELETE = \"Tracker.Comments.Moderate\"") && !contracts.contains("UPDATE"))
        assertTrue(file("tracker-application/src/main/kotlin/com/example/tickets/tracker/application/Comments.kt").contains("fun delete("))

        val definition = mapper.readTree(file("entities/Comment.json"))
        val flags = listOf("create", "update", "delete").map { definition[it].asBoolean() }
        assertEquals(listOf(true, false, true), flags)
        assertEquals("Moderate", definition["deletePermission"].asString())
        assertTrue(
            report["next"].any {
                it.asString().startsWith("grant Tracker.Comments.Read, Tracker.Comments.Create, Tracker.Comments.Moderate")
            },
        )
    }

    @Test
    fun `--no-create leaves out POST and its permission, and its test makes rows through the use case`() {
        val (code, report) = eolent("module", "add", "Tracker", "--entity", "Account", "--no-create")
        assertEquals(0, code, report.toString())
        assertEquals(
            listOf("trackerAccountsList", "trackerAccountsGet", "trackerAccountsUpdate"),
            manifest["operations"].toList().map {
                it["operationId"].asString()
            },
        )
        val controller = file("tracker-api/src/main/kotlin/com/example/tickets/tracker/api/AccountsController.kt")
        assertFalse(controller.contains("PostMapping") || controller.contains("CREATED"))
        val test = app.resolve("src/test/kotlin/com/example/tickets/AccountsApiTest.kt").readText()
        assertTrue(test.contains("TenantContext.inTenant") && test.contains("the API has no create"))
    }

    @Test
    fun `--delete-permission is checked`() {
        assertEquals(2, eolent("module", "add", "Tracker", "--entity", "A", "--delete-permission").first)
        val withoutDelete = eolent("module", "add", "Tracker", "--entity", "A", "--delete-permission", "Moderate")
        assertEquals(1, withoutDelete.first)
        assertTrue(withoutDelete.second["error"].asString().contains("give --delete too"))
        assertEquals(1, eolent("module", "add", "Tracker", "--entity", "A", "--delete", "--delete-permission", "moderate").first)
        assertEquals(1, eolent("module", "add", "Tracker", "--entity", "A", "--delete", "--delete-permission", "Update").first)
    }
}
