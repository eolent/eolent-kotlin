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

/** `eolent job add` and `eolent client add` in a module of an application that `eolent new` made, through the launcher. */
class IntegrationsCommandTest {
    private val version = System.getProperty("eolent.cli.version")
    private val jar = Path.of(System.getProperty("eolent.cli.jar"))
    private val work = Files.createTempDirectory("eolent-integrations-test")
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
        check(eolent(app, "module", "add", "Rates", "--entity", "Rate").first == 0) { "eolent module add failed" }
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

    private val manifestPath = "modules/rates/rates-api/src/main/resources/META-INF/eolent/modules/rates/module.json"

    private fun manifest(): JsonNode = mapper.readTree(app.resolve(manifestPath).readText())

    @Test
    fun `add kafka puts the module, a development broker and its dev settings into the application, once`() {
        val (code, report) = eolent(app, "add", "kafka")

        assertEquals(0, code, report.toString())
        assertTrue("implementation(libs.eolent.kafka)" in app.resolve("build.gradle.kts").readText())
        assertTrue("eolent-kafka = { module = " in app.resolve("gradle/libs.versions.toml").readText())
        assertTrue("image: apache/kafka:4.1.1" in app.resolve("compose.yaml").readText())
        val properties = app.resolve("src/main/resources/application-dev.properties").readText()
        assertTrue("eolent.kafka.security-protocol=PLAINTEXT\n" in properties)
        assertTrue("eolent.kafka.topic-out=events\neolent.kafka.event-types=rates.*\n" in properties)

        val (again, second) = eolent(app, "add", "kafka")

        assertEquals(0, again, second.toString())
        assertEquals(setOf("skipped"), statuses(second))
        assertEquals(properties, app.resolve("src/main/resources/application-dev.properties").readText())
    }

    @Test
    fun `job add writes the class, its registration, its manifest entry with a run permission, and a test`() {
        val (code, report) =
            eolent(
                app,
                "job",
                "add",
                "Cnb.Load",
                "--module",
                "Rates",
                "--cron",
                "45 14 * * MON-FRI",
                "--time-zone",
                "Europe/Prague",
                "--calendar",
                "workingDays:CZ",
            )
        assertEquals(0, code, report.toString())
        val next = report["next"].joinToString("\n") { it.asString() }
        assertTrue("POST /api/v1/jobs/Rates.Cnb.Load/actions/run with an Idempotency-Key" in next, next)
        assertTrue("GET /api/v1/job-runs/{jobRunId}" in next, next)
        val work =
            app.resolve("modules/rates/rates-application/src/main/kotlin/com/example/tickets/rates/application/CnbLoadJob.kt").readText()
        assertTrue("context.checkNotCancelled()" in work && "failures" in work, "the job is a loop that goes on past a failed item")
        val configuration =
            app
                .resolve(
                    "modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/CnbLoadJobConfiguration.kt",
                ).readText()
        assertTrue("JobRegistration(\"Rates.Cnb.Load\", CnbLoadJob())" in configuration, configuration)
        assertTrue(
            app
                .resolve(
                    "src/test/kotlin/com/example/tickets/CnbLoadJobTest.kt",
                ).readText()
                .contains("JobSchedule.parse(\"45 14 * * MON-FRI\", \"Europe/Prague\")"),
        )
        val job = manifest()["jobs"][0]
        assertEquals("Rates.Cnb.Load", job["name"].asString())
        assertEquals("perTenant", job["tenancy"].asString())
        assertEquals("workingDays:CZ", job["schedule"]["calendar"].asString())
        assertEquals("Rates.Jobs.Run", job["runPermission"].asString())
        assertTrue(manifest()["permissions"].any { it["name"].asString() == "Rates.Jobs.Run" })
        val (again, repeat) =
            eolent(
                app,
                "job",
                "add",
                "Cnb.Load",
                "--module",
                "Rates",
                "--cron",
                "45 14 * * MON-FRI",
                "--time-zone",
                "Europe/Prague",
                "--calendar",
                "workingDays:CZ",
            )
        assertEquals(0, again)
        assertEquals(setOf("skipped"), statuses(repeat))
    }

    @Test
    fun `a host job gets a host run permission, or none, and no placeholder is left`() {
        assertEquals(0, eolent(app, "job", "add", "Rates.Prune", "--module", "Rates", "--tenancy", "host").first)
        assertEquals(0, eolent(app, "job", "add", "Archive", "--module", "Rates", "--tenancy", "host", "--no-run-permission").first)
        val jobs = manifest()["jobs"]
        assertEquals("Rates.HostJobs.Run", jobs[0]["runPermission"].asString())
        assertEquals("host", manifest()["permissions"].first { it["name"].asString() == "Rates.HostJobs.Run" }["scope"].asString())
        assertFalse(jobs[1].has("runPermission"))
        assertFalse(jobs[1].has("schedule"))
        val test = app.resolve("src/test/kotlin/com/example/tickets/ArchiveJobTest.kt").readText()
        assertFalse("{{" in test || "JobSchedule" in test, test)
    }

    @Test
    fun `a queued job gets queue, its run permission, the port that adds entries and a test, and a repeat changes nothing`() {
        val words = arrayOf("job", "add", "Offers.Send", "--module", "Rates", "--queue")
        val (status, report) = eolent(app, *words)
        assertEquals(0, status, report.toString())
        val job = manifest()["jobs"][0]
        assertEquals("Rates.Offers.Send", job["name"].asString())
        assertTrue(job["queue"].asBoolean())
        assertFalse(job.has("schedule"))
        assertEquals("Rates.Jobs.Run", job["runPermission"].asString())
        val code =
            app
                .resolve("modules/rates/rates-application/src/main/kotlin/com/example/tickets/rates/application/OffersSendJob.kt")
                .readText()
        assertTrue("context.key" in code, code)
        val test = app.resolve("src/test/kotlin/com/example/tickets/OffersSendJobTest.kt").readText()
        assertFalse("{{" in code || "{{" in test, test)
        assertTrue("eolent-jobs-contracts = " in app.resolve("gradle/libs.versions.toml").readText())
        val build = app.resolve("modules/rates/rates-application/build.gradle.kts").readText()
        assertTrue("    api(libs.eolent.jobs.contracts)" in build.lines(), build)
        assertTrue("entries.add(OffersSendJob.NAME, key)" in report.toString(), report.toString())
        val (again, repeat) = eolent(app, *words)
        assertEquals(0, again)
        assertEquals(setOf("skipped"), statuses(repeat))
    }

    @Test
    fun `job add checks its input before writing anything`() {
        for (args in listOf(
            listOf("job", "add", "load", "--module", "Rates"),
            listOf("job", "add", "Load", "--module", "Rates", "--tenancy", "everyone"),
            listOf("job", "add", "Load", "--module", "Rates", "--cron", "* * *"),
            listOf("job", "add", "Load", "--module", "Rates", "--cron", "45  14 * * MON-FRI"),
            listOf("job", "add", "Load", "--module", "Rates", "--cron", "45\t14 * * MON-FRI"),
            listOf("job", "add", "Load", "--module", "Rates", "--cron", "0 6 * * *", "--time-zone", "Mars/Olympus"),
            listOf("job", "add", "Load", "--module", "Rates", "--calendar", "workingDays"),
            listOf("job", "add", "Load", "--module", "Nope"),
            listOf("job", "add", "Load", "--module", "Rates", "--queue", "--cron", "0 6 * * *"),
            listOf("job", "add", "Load", "--module", "Rates", "--queue", "--tenancy", "host"),
            listOf("job", "add", "Load", "--module", "Rates", "--queue", "--no-run-permission"),
        )) {
            val (code, report) = eolent(app, *args.toTypedArray())
            assertEquals(1, code, "$args: $report")
        }
        assertFalse(manifest().has("jobs"))
    }

    @Test
    fun `client add writes the client in three layers, its settings, its dependency and a test`() {
        val (code, report) =
            eolent(
                app,
                "client",
                "add",
                "Cnb",
                "--module",
                "Rates",
                "--auth",
                "key",
                "--header",
                "X-Cnb-Key",
                "--base-address",
                "https://api.cnb.cz",
            )
        assertEquals(0, code, report.toString())
        val client =
            app
                .resolve(
                    "modules/rates/rates-infrastructure/src/main/kotlin/com/example/tickets/rates/infrastructure/HttpCnbClient.kt",
                ).readText()
        assertTrue("baseAddressSetting = \"Rates.Cnb.BaseAddress\"" in client, client)
        assertTrue("authentication = OutgoingAuthentication.ApiKeyHeader(\"Rates.Cnb.ApiKey\", \"X-Cnb-Key\")" in client, client)
        assertFalse(".header(" in client || "Settings" in client, client)
        assertTrue(
            app.resolve("modules/rates/rates-application/src/main/kotlin/com/example/tickets/rates/application/CnbClient.kt").exists(),
        )
        assertTrue(app.resolve("modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/CnbClientConfiguration.kt").exists())
        assertTrue(app.resolve("src/test/kotlin/com/example/tickets/CnbClientTest.kt").exists())
        val settings = manifest()["settings"]
        assertEquals("https://api.cnb.cz", settings.first { it["name"].asString() == "Rates.Cnb.BaseAddress" }["default"].asString())
        assertEquals("global", settings.first { it["name"].asString() == "Rates.Cnb.BaseAddress" }["scope"].asString())
        assertTrue("checkAddresses = true" in client, client)
        assertEquals("secret", settings.first { it["name"].asString() == "Rates.Cnb.ApiKey" }["valueType"].asString())
        assertTrue("api(libs.eolent.kernel.http)" in app.resolve("modules/rates/rates-infrastructure/build.gradle.kts").readText())
        // The application layer catches OutgoingCallFailure from the core kernel; it never depends on eolent-kernel-http.
        assertFalse("kernel.http" in app.resolve("modules/rates/rates-application/build.gradle.kts").readText())
        assertTrue("eolent-kernel-http = " in app.resolve("gradle/libs.versions.toml").readText())
        assertEquals(
            setOf("skipped"),
            statuses(
                eolent(
                    app,
                    "client",
                    "add",
                    "Cnb",
                    "--module",
                    "Rates",
                    "--auth",
                    "key",
                    "--header",
                    "X-Cnb-Key",
                    "--base-address",
                    "https://api.cnb.cz",
                ).second,
            ),
        )
    }

    @Test
    fun `bearer and basic are options of the client, with their settings`() {
        val octo =
            listOf("client", "add", "Octo", "--module", "Rates", "--auth", "bearer", "--base-address", "https://api.example.com/octo")
        assertEquals(0, eolent(app, *octo.toTypedArray()).first)
        val bank = listOf("client", "add", "Bank", "--module", "Rates", "--auth", "basic", "--base-address", "https://bank.example.com")
        assertEquals(0, eolent(app, *bank.toTypedArray()).first)
        val infrastructure = "modules/rates/rates-infrastructure/src/main/kotlin/com/example/tickets/rates/infrastructure"
        val octoClient = app.resolve("$infrastructure/HttpOctoClient.kt").readText()
        assertTrue("authentication = OutgoingAuthentication.Bearer(\"Rates.Octo.ApiKey\")" in octoClient, octoClient)
        val bankClient = app.resolve("$infrastructure/HttpBankClient.kt").readText()
        assertTrue("authentication = OutgoingAuthentication.Basic(\"Rates.Bank.User\", \"Rates.Bank.Password\")" in bankClient, bankClient)
        val settings = manifest()["settings"]
        assertEquals("secret", settings.first { it["name"].asString() == "Rates.Octo.ApiKey" }["valueType"].asString())
        assertEquals("string", settings.first { it["name"].asString() == "Rates.Bank.User" }["valueType"].asString())
        assertEquals("secret", settings.first { it["name"].asString() == "Rates.Bank.Password" }["valueType"].asString())
        val test = app.resolve("src/test/kotlin/com/example/tickets/BankClientTest.kt").readText()
        assertTrue("assertEquals(\"Basic dGVzdC11c2VyOnRlc3Qta2V5\", seen.get())" in test, test)
    }

    @Test
    fun `a client without a key has no secret setting, and client add checks its input`() {
        assertEquals(0, eolent(app, "client", "add", "Ares", "--module", "Rates").first)
        assertFalse(manifest()["settings"].any { it["name"].asString() == "Rates.Ares.ApiKey" })
        assertFalse(
            "apiKey" in
                app
                    .resolve(
                        "modules/rates/rates-infrastructure/src/main/kotlin/com/example/tickets/rates/infrastructure/HttpAresClient.kt",
                    ).readText(),
        )
        for (args in listOf(
            listOf("client", "add", "cnb", "--module", "Rates"),
            listOf("client", "add", "Vies", "--module", "Rates", "--auth", "token"),
            listOf("client", "add", "Vies", "--module", "Rates", "--base-address", "http://plain.example"),
            listOf("client", "add", "Vies", "--module", "Rates", "--header", "X-Key"),
            listOf("client", "add", "Vies", "--module", "Rates", "--auth", "bearer", "--header", "X-Key"),
        )) {
            assertEquals(1, eolent(app, *args.toTypedArray()).first, args.toString())
        }
    }

    @Test
    fun `action add writes the use case, the controller, the permission after the entity's, the operation and a test`() {
        val (code, report) =
            eolent(app, "action", "add", "Rates", "Rate", "refresh-availability", "--request", "note:string:200,force:bool:required")
        assertEquals(0, code, report.toString())
        val application = "modules/rates/rates-application/src/main/kotlin/com/example/tickets/rates/application"
        val action = app.resolve("$application/RateRefreshAvailabilityAction.kt").readText()
        assertTrue("data class RateRefreshAvailabilityRequest(" in action && "val force: Boolean," in action, action)
        assertTrue("Fields.required(Fields.bool(body, \"force\"), \"force\")" in action, action)
        val controller =
            app
                .resolve(
                    "modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/RateRefreshAvailabilityActionController.kt",
                ).readText()
        assertTrue("@PostMapping(\"/api/v1/rates/{rateId}/actions/refresh-availability\")" in controller, controller)
        assertTrue("@EolentOperation(\"ratesRatesRefreshAvailability\")" in controller, controller)
        val names = manifest()["permissions"].toList().map { it["name"].asString() }
        assertEquals(names.indexOf("Rates.Rates.Update") + 1, names.indexOf("Rates.Rates.RefreshAvailability"), names.toString())
        val operation = manifest()["operations"].first { it["operationId"].asString() == "ratesRatesRefreshAvailability" }
        assertEquals("/api/v1/rates/{rateId}/actions/refresh-availability", operation["path"].asString())
        assertEquals("POST", operation["method"].asString())
        val test = app.resolve("src/test/kotlin/com/example/tickets/RateRefreshAvailabilityActionTest.kt").readText()
        assertTrue("isForbidden" in test && "\"force\" to true" in test && "{{" !in test, test)
        assertEquals(
            setOf("skipped"),
            statuses(
                eolent(
                    app,
                    "action",
                    "add",
                    "Rates",
                    "Rate",
                    "refresh-availability",
                    "--request",
                    "note:string:200,force:bool:required",
                ).second,
            ),
        )
        val (record, recorded) = eolent(app, "action", "add", "Rates", "Rate", "Confirm", "--response", "ConfirmResult")
        assertEquals(0, record, recorded.toString())
        assertTrue("data class ConfirmResult(" in app.resolve("$application/RateConfirmAction.kt").readText())
    }

    @Test
    fun `action add --collection writes a literal path on the collection with its permission, use case and test and answers a record`() {
        val (code, report) =
            eolent(
                app,
                "action",
                "add",
                "Rates",
                "Rate",
                "sync",
                "--collection",
                "--request",
                "force:bool",
                "--response",
                "SyncResult",
            )
        assertEquals(0, code, report.toString())
        val action =
            app
                .resolve("modules/rates/rates-application/src/main/kotlin/com/example/tickets/rates/application/RateSyncAction.kt")
                .readText()
        assertTrue("data class SyncResult(" in action && "val processed: Int," in action && "{{" !in action, action)
        assertTrue("fun run(request: RateSyncRequest): SyncResult =" in action, action)
        val controller =
            app.resolve("modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/RateSyncActionController.kt").readText()
        assertTrue("@PostMapping(\"/api/v1/rates/actions/sync\")" in controller && "{rateId}" !in controller, controller)
        assertTrue("@EolentOperation(\"ratesRatesSync\")" in controller && "{{" !in controller, controller)
        val names = manifest()["permissions"].toList().map { it["name"].asString() }
        assertEquals(names.indexOf("Rates.Rates.Update") + 1, names.indexOf("Rates.Rates.Sync"), names.toString())
        val operation = manifest()["operations"].first { it["operationId"].asString() == "ratesRatesSync" }
        assertEquals("/api/v1/rates/actions/sync", operation["path"].asString())
        assertEquals("POST", operation["method"].asString())
        val test = app.resolve("src/test/kotlin/com/example/tickets/RateSyncActionTest.kt").readText()
        assertTrue("/api/v1/rates/actions/sync" in test && "isForbidden" in test && "\"force\" to true" in test && "{{" !in test, test)
        assertEquals(
            setOf("skipped"),
            statuses(
                eolent(
                    app,
                    "action",
                    "add",
                    "Rates",
                    "Rate",
                    "sync",
                    "--collection",
                    "--request",
                    "force:bool",
                    "--response",
                    "SyncResult",
                ).second,
            ),
        )
        // A verb is a row action or a collection action of an entity, never both.
        assertEquals(1, eolent(app, "action", "add", "Rates", "Rate", "sync", "--response", "SyncResult").first)
        assertEquals(0, eolent(app, "action", "add", "Rates", "Rate", "confirm").first)
        assertEquals(1, eolent(app, "action", "add", "Rates", "Rate", "confirm", "--collection", "--response", "ConfirmResult").first)
    }

    @Test
    fun `action add --collection needs a record of its own as the answer`() {
        for (args in listOf(
            listOf("action", "add", "Rates", "Rate", "sync", "--collection"),
            listOf("action", "add", "Rates", "Rate", "sync", "--collection", "--response", "entity"),
        )) {
            val (code, report) = eolent(app, *args.toTypedArray())
            assertEquals(1, code, "$args: $report")
        }
        assertFalse(manifest()["operations"].any { it["path"].asString().contains("/actions/") })
    }

    @Test
    fun `action add checks its input before writing anything`() {
        for (args in listOf(
            listOf("action", "add", "Rates", "Rate"),
            listOf("action", "add", "Rates", "Rate", "delete"),
            listOf("action", "add", "Rates", "Rate", "-confirm"),
            listOf("action", "add", "Rates", "Nope", "confirm"),
            listOf("action", "add", "Nope", "Rate", "confirm"),
            listOf("action", "add", "Rates", "Rate", "confirm", "--request", "apiKey:secret"),
            listOf("action", "add", "Rates", "Rate", "confirm", "--request", "rateId:guid:ref=Rate"),
            listOf("action", "add", "Rates", "Rate", "confirm", "--request", "state:string:values=A|B"),
            listOf("action", "add", "Rates", "Rate", "confirm", "--response", "result"),
        )) {
            val (code, report) = eolent(app, *args.toTypedArray())
            assertEquals(1, code, "$args: $report")
        }
        assertFalse(manifest()["operations"].any { it["path"].asString().contains("/actions/") })
    }

    @Test
    fun `attachments add writes the controller and its test, four operations, the dependency, and wires the files module in`() {
        val (code, report) = eolent(app, "attachments", "add", "Rates", "Rate")
        assertEquals(0, code, report.toString())
        val controller =
            app
                .resolve("modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/RateFilesController.kt")
                .readText()
        assertTrue("@GetMapping(\"/api/v1/rates/{rateId}/files/{fileId}/content\")" in controller, controller)
        assertTrue("@EolentOperation(\"ratesRateFilesCreate\")" in controller && "{{" !in controller, controller)
        assertTrue("RecordWithFiles(RateRow::class.java, \"Rates.Rate\")" in controller, controller)
        val operations = manifest()["operations"].filter { it["operationId"].asString().startsWith("ratesRateFiles") }
        assertEquals(
            mapOf(
                "ratesRateFilesList" to "Rates.Rates.Read",
                "ratesRateFilesDownload" to "Rates.Rates.Read",
                "ratesRateFilesCreate" to "Rates.Rates.Update",
                "ratesRateFilesDelete" to "Rates.Rates.Update",
            ),
            operations.associate { it["operationId"].asString() to it["permission"].asString() },
        )
        assertEquals("files", manifest()["dependencies"].single()["name"].asString())
        assertTrue("eolent-files = " in app.resolve("gradle/libs.versions.toml").readText())
        assertTrue("implementation(libs.eolent.files)" in app.resolve("build.gradle.kts").readText())
        assertTrue("implementation(libs.eolent.files)" in app.resolve("modules/rates/rates-api/build.gradle.kts").readText())
        assertTrue("eolent.files.folder" in app.resolve("src/main/resources/application-dev.properties").readText())
        val test = app.resolve("src/test/kotlin/com/example/tickets/RateFilesTest.kt").readText()
        assertTrue("MULTIPART_FORM_DATA" in test && "{{" !in test, test)
        assertEquals(setOf("skipped"), statuses(eolent(app, "attachments", "add", "Rates", "Rate").second))
        assertEquals(1, eolent(app, "attachments", "add", "Rates", "Nope").first)
        // An entity without its update operation has no files.
        assertEquals(0, eolent(app, "entity", "add", "Fixed", "--module", "Rates", "--field", "name:string:required", "--no-update").first)
        assertEquals(1, eolent(app, "attachments", "add", "Rates", "Fixed").first)
        val (refused, refusal) = eolent(app, "entity", "add", "Other", "--module", "Rates", "--no-update", "--attachments")
        assertEquals(1, refused, refusal.toString())
        assertFalse(app.resolve("modules/rates/rates-api/src/main/kotlin/com/example/tickets/rates/api/OtherFilesController.kt").exists())
        val (added, entity) = eolent(app, "entity", "add", "Quote", "--module", "Rates", "--field", "name:string:required", "--attachments")
        assertEquals(0, added, entity.toString())
        assertTrue(manifest()["operations"].any { it["operationId"].asString() == "ratesQuoteFilesList" })
    }

    private companion object {
        const val TIMEOUT_SECONDS = 120L
    }
}
