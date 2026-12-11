package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `--field name:secret`: a secret of the record, protected in its column and never shown (hub ADR 0026). */
class SecretFieldTest {
    private val app = Files.createTempDirectory("eolent-secret-test")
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

    private fun file(path: String) = app.resolve("modules/vault/$path").readText()

    @Test
    fun `a secret takes a name the audit redacts and no option but required`() {
        val refused =
            mapOf(
                "code:secret" to "must have a name that ends in",
                "apiToken:secret:20" to "no option but required",
                "apiToken:secret:required:default=x" to "no option but required",
                "apiToken:secret:ref=Source" to "no option but required",
            )
        for ((field, expected) in refused) {
            val problem = EntityField.parseAll(listOf("title:string:required", field)).second
            assertTrue(problem?.contains(expected) == true, "$field: $problem")
        }
        val taken = EntityField.parseAll(listOf("title:string:required", "apiToken:secret", "apiTokenIsSet:bool")).second
        assertTrue(taken?.contains("which is also a field") == true, taken)
        assertNull(EntityField.parseAll(listOf("title:string:required", "PASSWORD:secret:required", "apikey:secret")).second)
    }

    @Test
    fun `a secret has a protected column, a bean, a redacted property and a response without its value`() {
        val (code, report) =
            eolent("module", "add", "Vault", "--entity", "Source", "--field", "name:string:required", "--field", "password:secret:required")
        assertEquals(0, code, report.toString())
        val useCases = file("vault-application/src/main/kotlin/com/example/tickets/vault/application/Sources.kt")
        assertTrue(useCases.contains("secrets.protect(SourceSecrets.PASSWORD, id, it)"), useCases)
        assertTrue(useCases.contains("column = \"password\""), useCases)
        val controller = file("vault-api/src/main/kotlin/com/example/tickets/vault/api/SourcesController.kt")
        assertTrue(controller.contains("val passwordIsSet: Boolean") && !controller.contains("val password:"), controller)
        assertTrue(file("vault-api/src/main/kotlin/com/example/tickets/vault/api/SourceConfiguration.kt").contains("SecretColumn"))
        assertTrue(
            file("vault-infrastructure/src/main/kotlin/com/example/tickets/vault/infrastructure/JpaSourceStore.kt")
                .contains("@DynamicUpdate"),
        )
        val manifest = mapper.readTree(file("vault-api/src/main/resources/META-INF/eolent/modules/vault/module.json"))
        assertEquals(listOf("password"), manifest["entities"].first()["sensitiveProperties"].toList().map { it.asString() })
        val migrations = app.resolve("src/main/resources/db/migration")
        for (vendor in listOf("postgresql", "mysql")) {
            val sql =
                migrations
                    .resolve(vendor)
                    .toFile()
                    .listFiles()
                    .orEmpty()
                    .joinToString { it.readText() }
            assertTrue(sql.contains(Regex("password\\s+text")), "$vendor: $sql")
        }
    }

    @Test
    fun `--ui is refused for a secret before anything is written`() {
        val (code, report) =
            eolent("module", "add", "Vault", "--entity", "Source", "--field", "name:string:required", "--field", "token:secret", "--ui")
        assertEquals(1, code, report.toString())
        assertTrue(report["error"].asString().contains("no write-only input yet"), report.toString())
        assertFalse(app.resolve("modules/vault").exists())
    }
}
