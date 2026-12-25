package com.eolentislabs.eolent.cli.hosting

import com.eolentislabs.eolent.cli.CliApp
import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ToolResult
import tools.jackson.databind.JsonNode
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.time.Duration
import java.time.Instant
import java.util.zip.GZIPInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A request the fake network saw. */
private class Seen(
    val method: String,
    val url: String,
    val headers: Map<String, String>,
    val body: ByteArray?,
) {
    val text: String get() = body?.toString(Charsets.UTF_8).orEmpty()
}

/** Answers from memory: one queue of answers per "METHOD url" (the last one repeats), and a record of what was asked. */
private class FakeNetwork : Http {
    val seen = mutableListOf<Seen>()
    private val answers = mutableMapOf<String, MutableList<Pair<Int, String>>>()

    fun on(
        key: String,
        vararg replies: Pair<Int, String>,
    ) {
        answers[key] = replies.toMutableList()
    }

    override fun send(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: ByteArray?,
    ): HttpAnswer {
        seen += Seen(method, url, headers, body)
        val queue = answers[url.substringBefore('?').let { "$method $it" }] ?: return HttpAnswer(404, ByteArray(0))
        val (status, text) = if (queue.size > 1) queue.removeAt(0) else queue[0]
        return HttpAnswer(status, text.toByteArray())
    }

    fun asked(key: String): List<Seen> = seen.filter { "${it.method} ${it.url.substringBefore('?')}" == key }
}

class HostingTest {
    private val work: Path = Files.createTempDirectory("eolent-hosting-test")
    private val home = work.resolve("home")
    private val app = work.resolve("shop")
    private val network = FakeNetwork()
    private val prompt = ByteArrayOutputStream()
    private val environmentVariables = mutableMapOf<String, String>()
    private var clock = Instant.parse("2026-12-20T10:00:00Z")
    private val delays = mutableListOf<Duration>()
    private val secretAnswers = mutableMapOf<String, String>()

    private val server = "https://console.example.test"
    private val authority = "https://idp.example.test"

    init {
        app.createDirectories()
        app.resolve("eolent.json").writeText("""{"stack":"kotlin","name":"Shop","tenancy":"single"}""")
        app.resolve("Main.kt").writeText("fun main() {}")
    }

    @AfterTest
    fun clean() {
        work.toFile().deleteRecursively()
    }

    private fun environment() =
        HostingEnvironment(
            http = network,
            homeFolder = home,
            now = { clock },
            delay = {
                delays += it
                clock = clock.plus(it)
            },
            prompt = PrintStream(prompt, true),
            variable = { environmentVariables[it] },
            readSecret = { secretAnswers[it] },
        )

    private fun idp(vararg polls: Pair<Int, String>) {
        val configuration = """{"authority":"$authority","audience":"a","clientId":"cli-1","scope":"openid offline_access"}"""
        network.on("GET $server/api/v1/cli/configuration", 200 to configuration)
        network.on(
            "GET $authority/.well-known/openid-configuration",
            200 to """{"device_authorization_endpoint":"$authority/device","token_endpoint":"$authority/token"}""",
        )
        val started =
            """{"device_code":"dev-1","user_code":"ABCD-1234","verification_uri":"$authority/activate","expires_in":600,"interval":5}"""
        network.on("POST $authority/device", 200 to started)
        network.on("POST $authority/token", *polls)
    }

    private fun signedIn(expiresIn: Long = 3600) {
        val expires = clock.plusSeconds(expiresIn)
        val login = StoredLogin(server, "$authority/token", "cli-1", "access-secret", expires, "refresh-secret", "openid")
        CredentialStore(environment()).save(login)
    }

    // ---- login

    @Test
    fun `a person signs in after two pending answers and the sign-in is kept for them alone`() {
        idp(
            400 to """{"error":"authorization_pending"}""",
            400 to """{"error":"authorization_pending"}""",
            200 to """{"access_token":"access-secret","refresh_token":"refresh-secret","expires_in":3600}""",
        )
        val result = LoginCommands(environment()).login("$server/", dryRun = false)
        assertTrue(result.ok, result.error)
        assertContains(prompt.toString(), "enter the code ABCD-1234")
        assertEquals(3, delays.size)
        assertEquals(Duration.ofSeconds(5), delays[0])
        val stored = CredentialStore(environment()).find(server)
        assertEquals("access-secret", stored?.accessToken)
        assertFalse(result.steps.any { it.detail.orEmpty().contains("access-secret") })
        // Only a POSIX file system has permission bits to read (Windows keeps the file in the user's profile).
        if (home.fileSystem.supportedFileAttributeViews().contains("posix")) {
            val permissions = Files.getPosixFilePermissions(home.resolve("credentials.json"))
            assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), permissions)
        }
        assertContains(home.resolve("credentials.json").readText(), "\"server\"")
    }

    @Test
    fun `slow down makes the polling slower`() {
        idp(400 to """{"error":"slow_down"}""", 200 to """{"access_token":"t","expires_in":60}""")
        assertTrue(LoginCommands(environment()).login(server, false).ok)
        assertEquals(listOf(5L, 10L), delays.map { it.seconds })
    }

    @Test
    fun `a refusal or an ended code fails with what to do and stores nothing`() {
        for ((error, expected) in listOf("access_denied" to "refused", "expired_token" to "ended")) {
            network.seen.clear()
            idp(400 to """{"error":"$error"}""")
            val result = LoginCommands(environment()).login(server, false)
            assertFalse(result.ok)
            assertContains(result.error.orEmpty(), expected)
            assertFalse(home.resolve("credentials.json").exists())
        }
    }

    @Test
    fun `a code that is not used before it ends fails without asking the provider forever`() {
        idp(400 to """{"error":"authorization_pending"}""")
        val result = LoginCommands(environment()).login(server, false)
        assertFalse(result.ok)
        assertContains(result.error.orEmpty(), "ended")
        assertTrue(delays.size < 200)
    }

    @Test
    fun `an installation without the client and a provider without the device flow each say so`() {
        network.on("GET $server/api/v1/cli/configuration", 404 to "")
        assertContains(LoginCommands(environment()).login(server, false).error.orEmpty(), "Applications__Cli__ClientId")
        idp()
        network.on("GET $authority/.well-known/openid-configuration", 200 to """{"token_endpoint":"$authority/token"}""")
        assertContains(LoginCommands(environment()).login(server, false).error.orEmpty(), "device")
    }

    @Test
    fun `a token goes only over https and nothing is asked of another address`() {
        for (address in listOf("http://console.example.test", "ftp://x.example.test", "console.example.test")) {
            val result = LoginCommands(environment()).login(address, false)
            assertFalse(result.ok)
            assertContains(result.error.orEmpty(), "https")
        }
        assertTrue(network.seen.isEmpty())
    }

    @Test
    fun `a console on this computer may use http and a provider that points to plain http is refused`() {
        val configuration = """{"authority":"http://idp.example.test","clientId":"c","scope":"s"}"""
        network.on("GET http://localhost:5000/api/v1/cli/configuration", 200 to configuration)
        val result = LoginCommands(environment()).login("http://localhost:5000", false)
        assertFalse(result.ok)
        assertContains(result.error.orEmpty(), "http://idp.example.test")
        assertEquals(1, network.seen.size)
    }

    @Test
    fun `a dry run asks nobody and writes nothing`() {
        val result = LoginCommands(environment()).login(server, true)
        assertTrue(result.ok && result.dryRun)
        assertTrue(network.seen.isEmpty())
        assertFalse(home.exists())
    }

    @Test
    fun `an access token that ends within a minute is renewed and the new one is kept`() {
        signedIn(expiresIn = 30)
        network.on("POST $authority/token", 200 to """{"access_token":"new-access","expires_in":3600}""")
        assertEquals("new-access", CredentialStore(environment()).token(server))
        assertContains(network.seen.single().text, "grant_type=refresh_token")
        assertEquals("refresh-secret", CredentialStore(environment()).find(server)?.refreshToken)
        assertEquals("new-access", CredentialStore(environment()).find(server)?.accessToken)
    }

    @Test
    fun `a renewal the provider refuses tells the person to sign in again`() {
        signedIn(expiresIn = 10)
        network.on("POST $authority/token", 400 to """{"error":"invalid_grant"}""")
        val failure = runCatching { CredentialStore(environment()).token(server) }.exceptionOrNull()
        assertContains(failure?.message.orEmpty(), "eolent login $server")
    }

    @Test
    fun `a token in the environment is used instead of any stored sign-in`() {
        assertNull(CredentialStore(environment()).token(server))
        environmentVariables["EOLENT_TOKEN"] = "from-build-server"
        assertEquals("from-build-server", CredentialStore(environment()).token(server))
    }

    @Test
    fun `status lists the sign-ins and never a token, and logout forgets one`() {
        signedIn()
        environmentVariables["EOLENT_TOKEN"] = "build-secret"
        val status = LoginCommands(environment()).status()
        val text = status.steps.joinToString { "${it.target} ${it.detail}" }
        assertContains(text, server)
        assertContains(text, "renewed when used")
        assertContains(text, "EOLENT_TOKEN")
        assertFalse(text.contains("access-secret") || text.contains("refresh-secret") || text.contains("build-secret"))

        val out = LoginCommands(environment()).logout(null, dryRun = false)
        assertTrue(out.ok, out.error)
        assertTrue(CredentialStore(environment()).all().isEmpty())
        environmentVariables.remove("EOLENT_TOKEN")
        assertContains(LoginCommands(environment()).status().error.orEmpty(), "Not signed in")
    }

    @Test
    fun `logout without an address needs exactly one sign-in`() {
        assertFalse(LoginCommands(environment()).logout(null, false).ok)
        signedIn()
        CredentialStore(environment()).save(StoredLogin("https://other.example.test", "t", "c", "a", clock.plusSeconds(100), null, ""))
        val result = LoginCommands(environment()).logout(null, false)
        assertFalse(result.ok)
        assertContains(result.error.orEmpty(), "several")
        assertTrue(LoginCommands(environment()).logout("https://other.example.test", false).ok)
        assertEquals(1, CredentialStore(environment()).all().size)
    }

    // ---- deploy

    private fun console(
        applications: String = """{"items":[]}""",
        deployments: List<Pair<Int, String>> = listOf(200 to """{"state":"Succeeded","address":"shop.example.test"}"""),
    ) {
        network.on("GET $server/api/v1/applications", 200 to applications)
        network.on("POST $server/api/v1/applications", 201 to """{"id":"app-1"}""")
        val settings = """{"items":[{"id":"s1","name":"Shop.Currency","value":"EUR","version":"v7"}]}"""
        network.on("GET $server/api/v1/applications/app-1/settings", 200 to settings)
        network.on("GET $server/api/v1/applications/app-1/secrets", 200 to """{"items":[]}""")
        network.on("POST $server/api/v1/applications/app-1/settings", 201 to "{}")
        network.on("POST $server/api/v1/applications/app-1/secrets", 201 to "{}")
        network.on("PATCH $server/api/v1/applications/app-1/settings/s1", 200 to "{}")
        network.on("POST $server/api/v1/applications/app-1/uploads", 201 to """{"id":"up-1","unusedFiles":["old.txt"]}""")
        network.on("POST $server/api/v1/applications/app-1/deployments", 202 to """{"id":"dep-1","release":3}""")
        network.on("GET $server/api/v1/applications/app-1/deployments/dep-1", *deployments.toTypedArray())
    }

    private fun deploy(options: DeployOptions = DeployOptions(folder = app)): Report = DeployCommand(environment()).run(options)

    @Test
    fun `an address the Console gives with its scheme is shown as it is, not with a second one`() {
        signedIn()
        console(deployments = listOf(200 to """{"state":"Succeeded","address":"https://shop.apps.example.test"}"""))
        val result = deploy()
        assertTrue(result.ok, result.error)
        val detail = result.steps.joinToString { it.detail.orEmpty() }
        assertContains(detail, "online at https://shop.apps.example.test")
        assertFalse(detail.contains("https://https://"))
    }

    @Test
    fun `a new application is created, the source uploaded and the deployment followed to online`() {
        signedIn()
        val running = 200 to """{"state":"Running","steps":[{"step":"build"}]}"""
        console(deployments = listOf(running, 200 to """{"state":"Succeeded","address":"shop.example.test"}"""))
        val result = deploy()
        assertTrue(result.ok, result.error)
        assertNull(result.exitCode)
        assertEquals("dep-1", result.data?.get("deploymentId"))
        assertEquals("Succeeded", result.data?.get("state"))
        assertEquals("shop.example.test", result.data?.get("address"))
        val create = network.asked("POST $server/api/v1/applications").single()
        assertContains(create.text, """"slug":"shop"""")
        assertContains(create.text, """"name":"Shop"""")
        assertContains(create.text, """"tenancyMode":"Single"""")
        assertNotNull(create.headers["Idempotency-Key"])
        assertEquals("Bearer access-secret", create.headers["Authorization"])
        assertEquals("application/gzip", network.asked("POST $server/api/v1/applications/app-1/uploads").single().headers["Content-Type"])
        assertContains(app.resolve("eolent.json").readText(), "\"application\" : \"shop\"")
        assertFalse(result.steps.joinToString { it.detail.orEmpty() }.contains("access-secret"))
    }

    @Test
    fun `an existing application gets its settings and secrets, changed ones patched with the version`() {
        signedIn()
        console(applications = """{"items":[{"id":"app-1","slug":"shop"}]}""")
        environmentVariables["API_KEY"] = "key-value"
        val result = deploy(DeployOptions(app, settings = listOf("Shop.Currency=CZK", "Shop.Mode=a=b"), secrets = listOf("API_KEY")))
        assertTrue(result.ok, result.error)
        assertTrue(network.asked("POST $server/api/v1/applications").isEmpty())
        val patch = network.asked("PATCH $server/api/v1/applications/app-1/settings/s1").single()
        assertEquals("\"v7\"", patch.headers["If-Match"])
        assertEquals("application/merge-patch+json", patch.headers["Content-Type"])
        assertContains(network.asked("POST $server/api/v1/applications/app-1/settings").single().text, "a=b")
        assertContains(network.asked("POST $server/api/v1/applications/app-1/secrets").single().text, "key-value")
        assertFalse(result.steps.joinToString { it.detail.orEmpty() + it.target }.contains("key-value"))
    }

    @Test
    fun `an unchanged setting is skipped`() {
        signedIn()
        console(applications = """{"items":[{"id":"app-1","slug":"shop"}]}""")
        val result = deploy(DeployOptions(app, settings = listOf("Shop.Currency=EUR")))
        assertTrue(result.ok, result.error)
        assertTrue(network.asked("PATCH $server/api/v1/applications/app-1/settings/s1").isEmpty())
    }

    @Test
    fun `a missing secret value is asked for and never taken from an argument`() {
        signedIn()
        console()
        val refused = deploy(DeployOptions(app, secrets = listOf("API_KEY")))
        assertEquals(2, refused.exitCode)
        assertContains(refused.error.orEmpty(), "API_KEY")
        secretAnswers["API_KEY"] = "typed"
        assertTrue(deploy(DeployOptions(app, secrets = listOf("API_KEY"))).ok)
    }

    @Test
    fun `settings the application needs are named in the refusal`() {
        signedIn()
        console()
        network.on(
            "POST $server/api/v1/applications/app-1/deployments",
            422 to """{"code":"Applications.Deployments.SettingsMissing","names":"Shop.Currency, Shop.Mode"}""",
        )
        val result = deploy()
        assertFalse(result.ok)
        assertEquals(1, result.exitCode)
        assertContains(result.error.orEmpty(), "Shop.Currency, Shop.Mode")
        assertContains(result.error.orEmpty(), "--set NAME=value")
    }

    @Test
    fun `a failed build reports the step, the failure code and the end of the log`() {
        signedIn()
        val failed = """{"state":"Failed","step":"build","failureCode":"Build.Failed","logTail":"error: no main","restoredPrevious":true}"""
        console(deployments = listOf(200 to failed))
        val result = deploy()
        assertFalse(result.ok)
        assertEquals(1, result.exitCode)
        assertEquals("build", result.data?.get("step"))
        assertEquals("Build.Failed", result.data?.get("failureCode"))
        assertEquals("error: no main", result.data?.get("logTail"))
        val last =
            result.steps
                .last()
                .detail
                .orEmpty()
        assertContains(last, "previous release is running again")
        assertFalse(app.resolve("eolent.json").readText().contains("hosting"))
    }

    @Test
    fun `a deployment still running when the time is up is left running`() {
        signedIn()
        console(deployments = listOf(200 to """{"state":"Running"}"""))
        val result = deploy(DeployOptions(app, timeout = Duration.ofMinutes(1)))
        assertFalse(result.ok)
        assertContains(result.error.orEmpty(), "not stopped")
        assertEquals("dep-1", result.data?.get("deploymentId"))
    }

    @Test
    fun `no-wait returns when the deployment has started`() {
        signedIn()
        console()
        val result = deploy(DeployOptions(app, noWait = true))
        assertTrue(result.ok)
        assertEquals("dep-1", result.data?.get("deploymentId"))
        assertTrue(network.asked("GET $server/api/v1/applications/app-1/deployments/dep-1").isEmpty())
    }

    @Test
    fun `no-create refuses an application that does not exist`() {
        signedIn()
        console()
        val result = deploy(DeployOptions(app, noCreate = true))
        assertFalse(result.ok)
        assertTrue(network.asked("POST $server/api/v1/applications").isEmpty())
    }

    @Test
    fun `a name is never made up`() {
        signedIn()
        console()
        for (bad in listOf("Shop", "1shop", "shop-", "console", "xn--shop", "a")) {
            val result = deploy(DeployOptions(app, app = bad))
            assertEquals(2, result.exitCode, bad)
        }
        val odd = work.resolve("My App").also { it.createDirectories() }
        odd.resolve("Main.kt").writeText("x")
        assertEquals(2, deploy(DeployOptions(odd)).exitCode)
        app.resolve("eolent.json").writeText("""{"hosting":{"application":"named"}}""")
        network.on("GET $server/api/v1/applications", 200 to """{"items":[{"id":"app-1","slug":"named"}]}""")
        assertTrue(deploy().ok)
        assertContains(network.asked("GET $server/api/v1/applications").last().url, "q=named")
    }

    @Test
    fun `not signed in, or refused, ends with exit code 3`() {
        console()
        val none = deploy(DeployOptions(app, server = server))
        assertEquals(3, none.exitCode)
        assertContains(none.next.orEmpty().joinToString(), "eolent login")
        signedIn()
        for (status in listOf(401, 403)) {
            network.on("GET $server/api/v1/applications", status to """{"title":"No"}""")
            assertEquals(3, deploy().exitCode, status.toString())
        }
        environmentVariables["EOLENT_TOKEN"] = "t"
        CredentialStore(environment()).remove(server)
        assertEquals(2, deploy().exitCode)
    }

    @Test
    fun `the server must be https and a dry run changes nothing and asks nobody`() {
        signedIn()
        assertEquals(2, deploy(DeployOptions(app, server = "http://console.example.test")).exitCode)
        val before = network.seen.size
        val planned = deploy(DeployOptions(app, dryRun = true))
        assertTrue(planned.ok && planned.dryRun)
        assertEquals(before, network.seen.size)
        assertEquals(
            "",
            app
                .resolve("eolent.json")
                .readText()
                .takeIf { it.contains("hosting") }
                .orEmpty(),
        )
    }

    // ---- packer

    @Test
    fun `the packer is deterministic, leaves out what is not source and says so`() {
        app.resolve("src").createDirectories()
        app.resolve("src/A.kt").writeText("a")
        app.resolve("src/B.kt").writeText("b")
        app.resolve(".env").writeText("SECRET=1")
        app.resolve(".env.example").writeText("SECRET=")
        app.resolve("server.pem").writeText("k")
        app.resolve("store.p12").writeText("k")
        app.resolve("keys/id_rsa").also { it.parent.createDirectories() }.writeText("k")
        app.resolve("data.sqlite").writeText("d")
        app.resolve("node_modules/x").createDirectories()
        app.resolve("node_modules/x/i.js").writeText("i")
        app.resolve(".git").createDirectories()
        app.resolve(".git/HEAD").writeText("h")
        app.resolve("web/dist").createDirectories()
        app.resolve("web/dist/i.js").writeText("i")
        app.resolve("build.gradle.kts").writeText("")
        app.resolve("build").createDirectories()
        app.resolve("build/out.class").writeText("c")
        app.resolve("src/big.bin").writeBytes(ByteArray(21 * 1024 * 1024))
        val first = SourcePacker.pack(app, includeLarge = false)
        val second = SourcePacker.pack(app, includeLarge = false)
        assertContentEquals(first.archive, second.archive)
        val names = tarNames(first.archive)
        assertEquals(listOf(".env.example", "Main.kt", "build.gradle.kts", "eolent.json", "src/A.kt", "src/B.kt"), names)
        val left = first.left.joinToString("\n")
        val words =
            listOf(".env:", "server.pem", "store.p12", "id_rsa", "data.sqlite", "node_modules/", ".git/", "web/dist/", "build/", "big.bin")
        for (word in words) assertContains(left, word)
        assertTrue(tarNames(SourcePacker.pack(app, includeLarge = true).archive).contains("src/big.bin"))
    }

    @Test
    fun `bin, obj and backups are left out at the root only, where deeper they may be packages`() {
        for (path in listOf("bin/x.sh", "backups/a.sql", "src/main/kotlin/shop/bin/Tool.kt", "modules/backups/B.kt")) {
            app.resolve(path).parent.createDirectories()
            app.resolve(path).writeText("x")
        }
        val names = tarNames(SourcePacker.pack(app, false).archive)
        assertTrue("src/main/kotlin/shop/bin/Tool.kt" in names && "modules/backups/B.kt" in names)
        assertFalse(names.any { it.startsWith("bin/") || it.startsWith("backups/") })
    }

    @Test
    fun `a repeated run starts the deployment with the same key`() {
        signedIn()
        console(applications = """{"items":[{"id":"app-1","slug":"shop"}]}""")
        deploy(DeployOptions(app, noWait = true))
        deploy(DeployOptions(app, noWait = true))
        val keys = network.asked("POST $server/api/v1/applications/app-1/deployments").map { it.headers["Idempotency-Key"] }
        assertEquals(2, keys.size)
        assertEquals(keys[0], keys[1])
        assertNotNull(keys[0])
        // A changed setting is a new attempt, not the answer of an earlier failed one.
        deploy(DeployOptions(app, noWait = true, settings = listOf("Shop.Mode=b")))
        assertTrue(network.asked("POST $server/api/v1/applications/app-1/deployments").last().headers["Idempotency-Key"] != keys[0])
    }

    @Test
    fun `an answer without an id is a failure with an exit code, not a crash`() {
        signedIn()
        console(applications = """{"items":[{"id":"app-1","slug":"shop"}]}""")
        network.on("POST $server/api/v1/applications/app-1/uploads", 201 to "{}")
        val result = deploy()
        assertFalse(result.ok)
        assertEquals(1, result.exitCode)
        assertContains(result.error.orEmpty(), "no id")
    }

    @Test
    fun `a long path is kept whole and the archive is a valid tar`() {
        val deep = "d".repeat(60) + "/" + "e".repeat(60) + "/file.txt"
        app.resolve(deep).parent.createDirectories()
        app.resolve(deep).writeText("deep")
        val names = tarNames(SourcePacker.pack(app, false).archive)
        assertTrue(deep in names)
        // GNU tar itself reads it, when it is installed.
        val file = work.resolve("source.tar.gz").also { it.writeBytes(SourcePacker.pack(app, false).archive) }
        val process = runCatching { ProcessBuilder("tar", "-tzf", file.toString()).redirectErrorStream(true).start() }.getOrNull()
        if (process != null) {
            val listing = process.inputStream.readBytes().toString(Charsets.UTF_8)
            assertEquals(0, process.waitFor(), listing)
            assertContains(listing, deep)
        }
    }

    // ---- command line

    private fun cli(vararg words: String): Pair<Int, String> {
        val out = ByteArrayOutputStream()
        val code =
            CliApp(PrintStream(out, true), PrintStream(ByteArrayOutputStream()), { _, _ -> ToolResult(0, "", "") }, environment())
                .run(words.toList(), app)
        return code to out.toString()
    }

    @Test
    fun `the command line reports a login status as one json document and exit codes follow the rules`() {
        val (code, json) = cli("login", "status", "--json")
        assertEquals(0, code)
        assertEquals("login status", hostingJson.readTree(json).textOf("command"))
        assertEquals(2, cli("deploy", "--bogus", "--json").first)
        assertEquals(2, cli("deploy", "--timeout", "soon", "--json").first)
        assertEquals(2, cli("deploy", "one", "two", "--json").first)
        assertEquals(2, cli("login", "--json").first)
        assertEquals(3, cli("deploy", "--json").first)
        signedIn()
        console()
        val (deployCode, deployJson) = cli("deploy", "--json", "--timeout", "5")
        assertEquals(0, deployCode, deployJson)
        val parsed: JsonNode = hostingJson.readTree(deployJson)
        assertEquals("dep-1", parsed["data"].textOf("deploymentId"))
        assertFalse(deployJson.contains("exitCode"))
        assertFalse(deployJson.contains("access-secret"))
    }

    private fun tarNames(archive: ByteArray): List<String> {
        val bytes = GZIPInputStream(archive.inputStream()).readAllBytes()
        val names = mutableListOf<String>()
        var offset = 0
        var longName: String? = null
        while (offset + 512 <= bytes.size && bytes[offset].toInt() != 0) {
            val header = bytes.copyOfRange(offset, offset + 512)
            val name = String(header, 0, 100, Charsets.UTF_8).trimEnd('\u0000')
            val size = String(header, 124, 11, Charsets.US_ASCII).trim().toInt(8)
            val type = header[156].toInt().toChar()
            if (type == 'L') {
                longName = String(bytes, offset + 512, size - 1, Charsets.UTF_8)
            } else {
                names += longName ?: name
                longName = null
            }
            offset += 512 + (size + 511) / 512 * 512
        }
        return names
    }
}
