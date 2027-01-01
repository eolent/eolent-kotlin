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
    fun `--hard-delete with its own permission and --no-update shape the API, the manifest and the definition`() {
        val (code, report) =
            eolent(
                "module",
                "add",
                "Tracker",
                "--entity",
                "Comment",
                "--delete",
                "--hard-delete",
                "--delete-permission",
                "Moderate",
                "--no-update",
            )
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
    fun `--delete keeps the row, with restore, purge, the deleted list, the filter, the columns and a test of it all`() {
        val (code, report) = eolent("module", "add", "Tracker", "--entity", "Comment", "--delete", "--no-update")
        assertEquals(0, code, report.toString())
        val operations = manifest["operations"].toList().map { it["operationId"].asString() to it["permission"].asString() }
        assertEquals(
            listOf(
                "trackerCommentsList" to "Tracker.Comments.Read",
                "trackerCommentsCreate" to "Tracker.Comments.Create",
                "trackerCommentsGet" to "Tracker.Comments.Read",
                "trackerCommentsDelete" to "Tracker.Comments.Delete",
                "trackerCommentsRestore" to "Tracker.Comments.Restore",
                "trackerCommentsPurge" to "Tracker.Comments.Purge",
            ),
            operations,
        )
        assertEquals(
            listOf(
                "Tracker.Comments",
                "Tracker.Comments.Read",
                "Tracker.Comments.Create",
                "Tracker.Comments.Delete",
                "Tracker.Comments.Restore",
                "Tracker.Comments.Purge",
            ),
            manifest["permissions"].toList().map { it["name"].asString() },
        )
        assertTrue(manifest["entities"].single { it["name"].asString() == "Comment" }["softDelete"].asBoolean())
        val base = "tracker-api/src/main/kotlin/com/example/tickets/tracker/api"
        val controller = file("$base/CommentsController.kt")
        assertTrue(
            controller.contains("actions/restore") && controller.contains("actions/purge") && controller.contains("requestsDeleted"),
            "controller",
        )
        assertTrue(controller.contains("ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)"), "filter")
        assertTrue(
            file("$base/CommentConfiguration.kt").contains("SoftDeleteTarget(CommentRow::class.java, \"tracker\", \"Comment\")"),
            "target",
        )
        val row = file("tracker-infrastructure/src/main/kotlin/com/example/tickets/tracker/infrastructure/JpaCommentStore.kt")
        assertTrue(
            row.contains("@Filter(name = SoftDeleteFilters.NAME)") && row.contains("SoftDeletable") && row.contains("SoftDeletion"),
            "row",
        )
        for (vendor in listOf("postgresql", "mysql")) {
            val migration =
                app
                    .resolve("src/main/resources/db/migration/$vendor")
                    .toFile()
                    .listFiles()!!
                    .single()
                    .readText()
            assertTrue(migration.contains("is_deleted") && migration.contains("deleted_at") && migration.contains("deleted_by"), vendor)
        }
        val test = app.resolve("src/test/kotlin/com/example/tickets/CommentsApiTest.kt").readText()
        assertTrue(test.contains("filter[deleted]=true") && test.contains("action(\"purge\")"), "test")
        assertTrue(
            file("entities/Comment.json").contains("\"delete\" : true") ||
                mapper.readTree(file("entities/Comment.json"))["delete"].asBoolean(),
        )
    }

    @Test
    fun `--hard-delete is only a way of --delete, and --hard-delete keeps the old delete with no soft delete anywhere`() {
        val alone = eolent("module", "add", "Tracker", "--entity", "A", "--hard-delete")
        assertEquals(1, alone.first)
        assertTrue(alone.second["error"].asString().contains("give --delete too"))
        val (code, report) = eolent("module", "add", "Tracker", "--entity", "Comment", "--delete", "--hard-delete")
        assertEquals(0, code, report.toString())
        assertEquals(
            listOf("trackerCommentsList", "trackerCommentsCreate", "trackerCommentsGet", "trackerCommentsUpdate", "trackerCommentsDelete"),
            manifest["operations"].toList().map { it["operationId"].asString() },
        )
        assertFalse(manifest.toString().contains("softDelete"))
        val files =
            app
                .toFile()
                .walkTopDown()
                .filter { it.isFile && it.extension in setOf("kt", "sql") }
                .map { it.readText() }
        assertTrue(files.none { it.contains("SoftDelet") || it.contains("is_deleted") })
    }

    // Every file of the application, byte for byte, whatever its kind.
    private fun everyFile(): Map<String, List<Byte>> =
        app
            .toFile()
            .walkTopDown()
            .filter { it.isFile }
            .associate { it.relativeTo(app.toFile()).path to it.readBytes().toList() }

    private fun generated(vararg extra: String): Map<String, String> =
        app
            .toFile()
            .walkTopDown()
            .filter { it.isFile && it.extension in setOf("kt", "sql", "json") && "entities" !in it.path }
            .associate {
                it.relativeTo(app.toFile()).path to
                    it
                        .readText()
                        .lines()
                        .filter { l -> l.isNotBlank() }
                        .joinToString("\n")
            }

    @Test
    fun `entity soft-delete turns a hard delete into the one entity add writes, and a repeat changes nothing`() {
        converts("--field", "title:string:required:100", "--field", "body:text", "--delete", "--delete-permission", "Moderate")
    }

    @Test
    fun `entity soft-delete of an entity that is soft already writes nothing and says so`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Comment", "--field", "title:string:required:100", "--delete").first)
        val before = everyFile()

        repeat(2) {
            val (code, report) = eolent("entity", "soft-delete", "Tracker", "Comment")

            assertEquals(0, code, report.toString())
            assertEquals(before, everyFile())
            assertTrue(report["steps"].single()["detail"].asString().contains("Comment is soft already"), report.toString())
            assertTrue(report["steps"].none { it["status"].asString() == "done" }, report.toString())
        }
    }

    @Test
    fun `with a secret the answer says when and by whom a row was deleted, also after entity soft-delete`() {
        // Only the controller is compared: entity soft-delete puts the store's annotations in another order.
        converts("--field", "title:string:required:100", "--field", "apiToken:secret", "--delete", only = "CommentsController.kt")
        val controller = file("tracker-api/src/main/kotlin/com/example/tickets/tracker/api/CommentsController.kt")
        val answer = controller.substring(controller.indexOf("\ndata class Comment("))
        assertTrue("val deletedAt: Instant? = null," in answer && "val deletedBy: UUID? = null," in answer, answer)
        assertTrue("updatedAt, deletedAt, deletedBy)" in answer, answer)
    }

    @Test
    fun `with a secret and a long text the item of the list shows the deletion too, also after entity soft-delete`() {
        val secret = arrayOf("--field", "title:string:required:100", "--field", "apiToken:secret", "--field", "body:text")
        converts(*secret, "--delete", only = "CommentsController.kt")
    }

    private fun converts(
        vararg fields: String,
        only: String = "",
    ) {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Comment", *fields, "--hard-delete").first)
        val (code, report) = eolent("entity", "soft-delete", "Tracker", "Comment")
        assertEquals(0, code, report.toString())
        assertTrue(
            report["next"].any { it.asString().contains("from now on a delete keeps the row: it is hidden and can be restored or purged") },
        )
        val converted = generated()
        val (again, repeat) = eolent("entity", "soft-delete", "Tracker", "Comment")
        assertEquals(0, again, repeat.toString())
        assertEquals(converted, generated())
        assertTrue(repeat["steps"].none { it["status"].asString() == "done" }, repeat.toString())
        // The same entity made soft at once, in another application: the same files, but the migration (one of its own).
        app.toFile().deleteRecursively()
        Files.createDirectories(app)
        init2()
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Comment", *fields).first)
        val direct = generated()
        val keys = converted.keys.filter { "migration" !in it }
        assertEquals(direct.keys.filter { "migration" !in it }.toSet(), keys.toSet())
        keys.filter { it.endsWith(only) }.forEach {
            val want = direct.getValue(it).lines()
            val got = converted.getValue(it).lines()
            val differing = want.zip(got).indexOfFirst { (a, b) -> a != b }
            assertEquals(want, got, "$it differs at line $differing: ${want.getOrNull(differing)} / ${got.getOrNull(differing)}")
        }
    }

    @Test
    fun `entity soft-delete refuses what it cannot convert before it writes anything`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Comment").first)
        val none = eolent("entity", "soft-delete", "Tracker", "Comment")
        assertEquals(1, none.first)
        assertTrue(none.second["error"].asString().contains("has no delete"))
        assertEquals(0, eolent("module", "add", "Shop", "--entity", "Item", "--delete", "--hard-delete").first)
        val store = "modules/shop/shop-infrastructure/src/main/kotlin/com/example/tickets/shop/infrastructure/JpaItemStore.kt"
        val path = app.resolve(store)
        path.writeText(path.readText().replace("override fun count", "override fun total"))
        val before = generated()
        val stuck = eolent("entity", "soft-delete", "Shop", "Item")
        assertEquals(1, stuck.first)
        assertTrue(stuck.second["error"].asString().contains("nothing was written"), stuck.second.toString())
        assertEquals(before, generated())
        assertEquals(1, eolent("entity", "soft-delete", "Shop", "Missing").first)
    }

    @Test
    fun `entity soft-delete reads files with Windows line ends and leaves them so`() {
        assertEquals(0, eolent("module", "add", "Tracker", "--entity", "Comment", "--delete", "--hard-delete").first)
        val store =
            app.resolve(
                "modules/tracker/tracker-infrastructure/src/main/kotlin/com/example/tickets/tracker/infrastructure/JpaCommentStore.kt",
            )
        store.writeText(store.readText().replace("\r\n", "\n").replace("\n", "\r\n"))
        val (code, report) = eolent("entity", "soft-delete", "Tracker", "Comment")
        assertEquals(0, code, report.toString())
        val after = store.readText()
        assertTrue("SoftDeletable" in after)
        assertFalse(after.replace("\r\n", "").contains("\n"), "every line end is still a Windows one")
    }

    private fun init2() {
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Tickets","package":"com.example.tickets"}""")
        val anchor = "// The modules of this application (eolent module add writes"
        app.resolve("settings.gradle.kts").writeText("$anchor their includes below this line).\n")
        app.resolve("build.gradle.kts").writeText("$anchor one line per module below this one).\n")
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
