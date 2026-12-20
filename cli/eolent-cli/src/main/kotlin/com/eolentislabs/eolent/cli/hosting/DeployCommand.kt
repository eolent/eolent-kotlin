@file:Suppress("CyclomaticComplexMethod", "NestedBlockDepth", "TooManyFunctions")

package com.eolentislabs.eolent.cli.hosting

import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.node.ObjectNode
import java.io.IOException
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID

/** What `eolent deploy` was asked: the application's folder, the Console, the name and the values to give. */
internal data class DeployOptions(
    val folder: Path,
    val server: String? = null,
    val app: String? = null,
    val settings: List<String> = emptyList(),
    val secrets: List<String> = emptyList(),
    val confirmMigrations: Boolean = false,
    val noWait: Boolean = false,
    val noCreate: Boolean = false,
    val includeLarge: Boolean = false,
    val timeout: Duration = Duration.ofMinutes(DEFAULT_MINUTES),
    val dryRun: Boolean = false,
) {
    companion object {
        const val DEFAULT_MINUTES = 30L
    }
}

/**
 * `eolent deploy`: packs the folder, finds or creates the application at the Console the person is signed in at, sets
 * the values given, uploads the source, starts the deployment and follows it until the application is online or has
 * failed. Every step is safe to run again: what the Console already has is skipped. Exit codes: 0 online, 1 failed,
 * 2 wrong command line, 3 not signed in or refused. The report's `data` names the deployment, its state and, on a
 * failure, the step, the failure code and the end of the log.
 */
internal class DeployCommand(
    private val environment: HostingEnvironment,
) {
    private val store = CredentialStore(environment)

    fun run(options: DeployOptions): Report {
        val steps = mutableListOf<ReportStep>()

        fun fail(
            message: String,
            code: Int,
            next: List<String>? = null,
            data: Map<String, String>? = null,
        ) = Report("deploy", ok = false, dryRun = options.dryRun, steps = steps, error = message, next = next, data = data, exitCode = code)

        // The application's name first: it needs nothing from the network.
        val (slug, slugProblem) = chooseApplication(options)
        if (slug == null) return fail(slugProblem!!, USAGE)
        val values = readValues(options)
        if (values.problem != null) return fail(values.problem, USAGE)
        val packed =
            try {
                SourcePacker.pack(options.folder, options.includeLarge)
            } catch (exception: IOException) {
                return fail("The folder ${options.folder} could not be read: ${exception.message}", USAGE)
            }
        val sha = sha256(packed.archive)
        val left = if (packed.left.isEmpty()) "" else "\nleft out:\n" + packed.left.joinToString("\n")
        steps +=
            ReportStep(
                "run",
                "pack ${options.folder}",
                if (options.dryRun) "planned" else "done",
                "${packed.files} files, ${packed.archive.size / KB} KB, sha256 ${sha.take(SHA_SHOWN)}$left",
            )
        if (packed.files == 0) return fail("There is nothing to pack: the folder holds no source files.", USAGE)

        val (server, serverProblem, serverCode) = chooseServer(options)
        if (server == null) return fail(serverProblem!!, serverCode, listOf("eolent login <Console address>"))

        if (options.dryRun) {
            steps += ReportStep("check", "$server: find the application $slug (created when it does not exist)", "planned")
            steps += ReportStep("run", "set ${values.settings.size} setting(s) and ${values.secrets.size} secret(s)", "planned")
            steps += ReportStep("run", "upload the source and start the deployment", "planned")
            return Report("deploy", ok = true, dryRun = true, steps = steps, error = null)
        }

        val token =
            try {
                store.token(server)
            } catch (exception: LoginException) {
                return fail(exception.message.orEmpty(), NOT_SIGNED_IN, listOf("eolent login $server"))
            } ?: return fail("Not signed in at $server.", NOT_SIGNED_IN, listOf("eolent login $server"))

        val secretValues = linkedMapOf<String, String>()
        for (name in values.secrets) {
            val value = environment.variable(name)?.takeIf { it.isNotEmpty() } ?: environment.readSecret(name)
            if (value.isNullOrEmpty()) {
                return fail(
                    "No value for the secret $name: set the environment variable $name, or run the command where someone can type it.",
                    USAGE,
                )
            }
            secretValues[name] = value
        }

        val client = ConsoleClient(environment.http, server, token)
        return try {
            runWithClient(options, client, slug, values.settings, secretValues, packed, sha, steps)
        } catch (exception: MalformedAnswer) {
            steps += ReportStep("check", server, "failed", exception.message)
            fail(exception.message.orEmpty(), 1)
        } catch (exception: IOException) {
            val timedOut = exception is java.net.http.HttpTimeoutException
            val said = if (timedOut) "did not answer in time" else "could not be reached (${exception.message})"
            if (!timedOut) steps += ReportStep("check", server, "failed", exception.message)
            fail("$server $said. Run the same command again: nothing is repeated that is already done.", 1)
        }
    }

    private fun chooseApplication(options: DeployOptions): Pair<String?, String?> {
        options.app?.let {
            return if (isShortName(it)) {
                it to null
            } else {
                null to "--app $it is not a short name: 2 to 40 lower-case letters, digits and hyphens, starting with a letter, " +
                    "not ending with a hyphen, and not console, www, api or internal."
            }
        }
        val named = readManifest(options.folder)?.get("hosting")?.textOf("application")
        if (named != null) {
            return if (isShortName(named)) {
                named to null
            } else {
                null to "eolent.json names the application \"$named\" under hosting.application, which is not a short name. " +
                    "Fix it or pass --app."
            }
        }
        val folder =
            options.folder
                .toAbsolutePath()
                .normalize()
                .fileName
                ?.toString()
                .orEmpty()
                .lowercase()
        return if (isShortName(folder)) {
            folder to null
        } else {
            null to "The folder name \"$folder\" is not a short name, and the name of an application never changes, " +
                "so none is chosen for you. " +
                "Pass --app <short name>: 2 to 40 lower-case letters, digits and hyphens, starting with a letter."
        }
    }

    private fun readManifest(folder: Path): JsonNode? =
        runCatching { hostingJson.readTree(Files.readString(folder.resolve("eolent.json"))) }
            .getOrNull()
            ?.takeIf { it.isObject }

    private class Values(
        val settings: List<Pair<String, String>>,
        val secrets: List<String>,
        val problem: String?,
    )

    private fun readValues(options: DeployOptions): Values {
        val settings = mutableListOf<Pair<String, String>>()
        for (text in options.settings) {
            val eq = text.indexOf('=')
            if (eq <= 0) return Values(emptyList(), emptyList(), "--set $text is not NAME=value.")
            settings += text.substring(0, eq) to text.substring(eq + 1)
        }
        val twice =
            (settings.map { it.first } + options.secrets)
                .groupingBy { it }
                .eachCount()
                .entries
                .firstOrNull { it.value > 1 }
        return if (twice == null) {
            Values(settings, options.secrets, null)
        } else {
            Values(emptyList(), emptyList(), "${twice.key} is named twice: a name is a setting or a secret, once.")
        }
    }

    private data class Chosen(
        val server: String?,
        val problem: String?,
        val code: Int,
    )

    private fun chooseServer(options: DeployOptions): Chosen {
        val named = options.server ?: environment.variable("EOLENT_SERVER")?.takeIf { it.isNotEmpty() }
        if (named != null) {
            return try {
                val address = CredentialStore.normalize(named)
                DeviceLogin.requireSecure(address)
                Chosen(address, null, 0)
            } catch (exception: LoginException) {
                Chosen(null, exception.message, USAGE)
            }
        }
        return try {
            val all = store.all()
            when {
                all.size == 1 -> {
                    Chosen(all[0].server, null, 0)
                }

                all.isEmpty() && !environment.variable("EOLENT_TOKEN").isNullOrEmpty() -> {
                    Chosen(null, "Name the Console with --server or the variable EOLENT_SERVER.", USAGE)
                }

                all.isEmpty() -> {
                    Chosen(null, "Not signed in. Run `eolent login <Console address>`.", NOT_SIGNED_IN)
                }

                else -> {
                    Chosen(
                        null,
                        "Signed in at several Consoles (${all.joinToString { it.server }}): " +
                            "name one with --server or the variable EOLENT_SERVER.",
                        USAGE,
                    )
                }
            }
        } catch (exception: LoginException) {
            Chosen(null, exception.message, NOT_SIGNED_IN)
        }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private fun runWithClient(
        options: DeployOptions,
        client: ConsoleClient,
        slug: String,
        settings: List<Pair<String, String>>,
        secrets: Map<String, String>,
        packed: PackedSource,
        sha: String,
        steps: MutableList<ReportStep>,
    ): Report {
        fun fail(
            message: String,
            code: Int,
            next: List<String>? = null,
            data: Map<String, String>? = null,
        ) = Report("deploy", ok = false, dryRun = false, steps = steps, error = message, next = next, data = data, exitCode = code)

        fun refused(
            answer: ConsoleAnswer,
            what: String,
        ): Report {
            steps += ReportStep("run", what, "failed", answer.message)
            return when (answer.status) {
                UNAUTHORIZED -> {
                    fail(
                        "The Console did not accept the sign-in. Sign in again.",
                        NOT_SIGNED_IN,
                        listOf("eolent login <Console address>"),
                    )
                }

                FORBIDDEN -> {
                    fail(
                        "You are not allowed to do this at the Console: ${answer.message}",
                        NOT_SIGNED_IN,
                        listOf("eolent login <Console address>"),
                    )
                }

                else -> {
                    fail(answer.message, 1)
                }
            }
        }

        // The application.
        val list = client.get("/api/v1/applications?limit=200&q=" + URLEncoder.encode(slug, Charsets.UTF_8))
        if (!list.success) return refused(list, "find the application $slug")
        val found = list.body?.get("items")?.firstOrNull { it.textOf("slug") == slug }
        val applicationId: String
        if (found != null) {
            applicationId = idOf(found.textOf("id"), "the list of applications")
            steps += ReportStep("check", "application $slug", "skipped", "it exists")
        } else {
            if (options.noCreate) return fail("There is no application $slug at this Console, and --no-create is set.", 1)
            val manifest = readManifest(options.folder)
            val body = linkedMapOf<String, Any>("name" to (manifest.textOf("name")?.takeIf { it.isNotEmpty() } ?: slug), "slug" to slug)
            when (manifest.textOf("tenancy")?.lowercase()) {
                "multi" -> body["tenancyMode"] = "Multi"
                "single" -> body["tenancyMode"] = "Single"
            }
            when (manifest.textOf("auth")?.lowercase()) {
                "own" -> body["signInMode"] = "Own"
                "oidc" -> body["signInMode"] = "Oidc"
            }
            val created = client.json("POST", "/api/v1/applications", body, idempotencyKey = newKey())
            if (!created.success) return refused(created, "create the application $slug")
            applicationId = idOf(created.text("id"), "the creation of the application")
            steps += ReportStep("run", "create the application $slug", "done", "the name never changes")
        }
        val root = "/api/v1/applications/$applicationId"

        // Settings and secrets: what the person gave, added or changed.
        for ((kind, values) in listOf("settings" to settings.toMap(), "secrets" to secrets)) {
            if (values.isEmpty()) continue
            val have = client.get("$root/$kind")
            if (!have.success) return refused(have, "read the $kind")
            val secret = kind == "secrets"
            for ((name, value) in values) {
                val item = have.body?.get("items")?.firstOrNull { it.textOf("name") == name }
                if (!secret && item != null && item.textOf("value") == value) {
                    steps += ReportStep("check", "setting $name", "skipped", "already has this value")
                    continue
                }
                val answer =
                    if (item != null) {
                        client.json("PATCH", "$root/$kind/${item.textOf("id")}", mapOf("value" to value), ifMatch = item.textOf("version"))
                    } else {
                        client.json("POST", "$root/$kind", mapOf("name" to name, "value" to value))
                    }
                val what = "${if (secret) "secret" else "setting"} $name"
                if (!answer.success) return refused(answer, what)
                steps += ReportStep("run", what, "done")
            }
        }

        // The source.
        val upload = client.send("POST", "$root/uploads", packed.archive, "application/gzip", null, null)
        if (!upload.success) return refused(upload, "upload the source")
        val uploadId = idOf(upload.text("id"), "the upload")
        val uploadDetail =
            if (upload.status ==
                OK
            ) {
                "the Console already had this exact source"
            } else {
                "${packed.archive.size / KB} KB, sha256 ${sha.take(SHA_SHOWN)}"
            }
        steps += ReportStep("run", "upload the source", "done", uploadDetail)
        val unused = upload.body?.get("unusedFiles")?.takeIf { it.isArray && it.size() > 0 }
        if (unused !=
            null
        ) {
            steps += ReportStep("check", "files the build does not use", "done", unused.joinToString(", ") { it.asString() })
        }

        // The deployment.
        val started =
            client.json(
                "POST",
                "$root/deployments",
                mapOf(
                    "uploadId" to uploadId,
                    "confirmMigrations" to options.confirmMigrations,
                ),
                idempotencyKey = deploymentKey(uploadId, options.confirmMigrations, settings, secrets),
            )
        if (!started.success) {
            if (started.code == "Applications.Deployments.SettingsMissing") {
                val names = started.text("names") ?: "some settings"
                steps += ReportStep("run", "start the deployment", "failed", "settings are missing: $names")
                return fail(
                    "The application needs values for: $names. Run the command again with --set " +
                        "NAME=value for a setting, or --secret NAME for a secret.",
                    1,
                    listOf("eolent deploy --app $slug --set ${names.split(',')[0].trim()}=<value>"),
                    mapOf("failureCode" to "Applications.Deployments.SettingsMissing", "missing" to names),
                )
            }
            return refused(started, "start the deployment")
        }
        val deploymentId = idOf(started.text("id"), "the start of the deployment")
        val release = started.body?.get("release")?.let { if (it.isString) it.asString() else it.toString() } ?: "?"
        steps += ReportStep("run", "start the deployment of release $release", "done", "id $deploymentId")
        if (options.noWait) {
            return Report(
                "deploy",
                ok = true,
                dryRun = false,
                steps = steps,
                error = null,
                data =
                    mapOf(
                        "deploymentId" to deploymentId,
                        "application" to slug,
                    ),
            )
        }
        return follow(options, client, root, deploymentId, slug, steps)
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod", "LongParameterList")
    private fun follow(
        options: DeployOptions,
        client: ConsoleClient,
        root: String,
        deploymentId: String,
        slug: String,
        steps: MutableList<ReportStep>,
    ): Report {
        val deadline = environment.now().plus(options.timeout)
        val shown = mutableSetOf<String>()
        while (true) {
            val answer = client.get("$root/deployments/$deploymentId")
            if (!answer.success) {
                steps += ReportStep("check", "follow the deployment", "failed", answer.message)
                return Report(
                    "deploy",
                    ok = false,
                    dryRun = false,
                    steps = steps,
                    error =
                        "The deployment could not be followed: ${answer.message} It may " +
                            "still be running at the Console (id $deploymentId).",
                    data = mapOf("deploymentId" to deploymentId),
                    exitCode = if (answer.status == UNAUTHORIZED || answer.status == FORBIDDEN) NOT_SIGNED_IN else 1,
                )
            }
            val body = answer.body ?: throw MalformedAnswer("the state of the deployment")
            body.get("steps")?.forEach { step ->
                val name = step.textOf("step")
                if (name != null && shown.add(name)) environment.prompt.println("  $name")
            }
            val state = answer.text("state")
            if (state in FINISHED) {
                val data = linkedMapOf("deploymentId" to deploymentId, "application" to slug, "state" to state.orEmpty())
                for (key in listOf("step", "failureCode", "logTail", "address")) {
                    answer.text(key)?.takeIf { it.isNotEmpty() }?.let {
                        data[key] =
                            it
                    }
                }
                val restored = body.get("restoredPrevious")?.asBoolean() == true
                if (state == "Succeeded") {
                    val address =
                        data["address"]?.let {
                            if (it.startsWith("http://", true) ||
                                it.startsWith("https://", true)
                            ) {
                                it
                            } else {
                                "https://$it"
                            }
                        }
                    steps += ReportStep("run", "deployment", "done", if (address != null) "online at $address" else "online")
                    if (recordApplication(options.folder, slug)) {
                        steps +=
                            ReportStep(
                                "edit",
                                options.folder.resolve("eolent.json").toString(),
                                "done",
                                "hosting.application names the application, so the next deploy needs no --app",
                            )
                    }
                    return Report("deploy", ok = true, dryRun = false, steps = steps, error = null, data = data)
                }
                val where = data["step"]?.let { " at the step $it" }.orEmpty()
                val code = data["failureCode"]?.let { " ($it)" }.orEmpty()
                val detail =
                    "$state$where$code" + (if (restored) "; the previous release is running again" else "") +
                        (data["logTail"]?.let { "\n$it" } ?: "")
                steps += ReportStep("run", "deployment", "failed", detail)
                return Report(
                    "deploy",
                    ok = false,
                    dryRun = false,
                    steps = steps,
                    error =
                        "The deployment ${state.orEmpty().lowercase()}$where$code. The end of its log is above and " +
                            "in data.logTail: fix the cause and run `eolent deploy` again.",
                    data = data,
                    exitCode = 1,
                )
            }
            if (!environment.now().plus(POLL).isBefore(deadline)) {
                steps +=
                    ReportStep("check", "deployment", "failed", "still ${state?.lowercase()} after ${options.timeout.toMinutes()} minutes")
                return Report(
                    "deploy",
                    ok = false,
                    dryRun = false,
                    steps = steps,
                    error = "The deployment is still running at the Console after the time allowed (id $deploymentId); it is not stopped.",
                    data = mapOf("deploymentId" to deploymentId, "state" to (state ?: "unknown")),
                    exitCode = 1,
                )
            }
            environment.delay(POLL)
        }
    }

    // eolent.json learns the name after the first success, so the next deploy needs no --app. Never overwrites a name already there.
    private fun recordApplication(
        folder: Path,
        slug: String,
    ): Boolean {
        val path = folder.resolve("eolent.json")
        return try {
            val manifest = hostingJson.readTree(Files.readString(path)) as? ObjectNode ?: return false
            if (manifest.get("hosting")?.get("application") != null) return false
            val hosting = (manifest.get("hosting") as? ObjectNode) ?: manifest.putObject("hosting")
            hosting.put("application", slug)
            Files.writeString(path, hostingJson.writer().with(SerializationFeature.INDENT_OUTPUT).writeValueAsString(manifest) + "\n")
            true
        } catch (_: IOException) {
            false
        } catch (
            @Suppress("TooGenericExceptionCaught") _: RuntimeException,
        ) {
            false
        }
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    // Derived from what is deployed: the source, the migration confirmation and the values. A run repeated after a lost answer returns the
    // same deployment, and one after the person changed the source or a value starts a new one. The same source and values after a failed
    // deployment get the Console's earlier answer for as long as it keeps the key; a new attempt then needs something to change.
    private fun deploymentKey(
        uploadId: String,
        confirmMigrations: Boolean,
        settings: List<Pair<String, String>>,
        secrets: Map<String, String>,
    ): String {
        val values = (settings.map { "s:${it.first}=${it.second}" } + secrets.map { "k:${it.key}=${it.value}" }).sorted().joinToString("\n")
        return sha256("deployment:$uploadId:$confirmMigrations:${sha256(values.toByteArray())}".toByteArray()).take(KEY_LENGTH)
    }

    private fun idOf(
        id: String?,
        what: String,
    ): String = id ?: throw MalformedAnswer(what)

    private class MalformedAnswer(
        what: String,
    ) : IOException(
            "The Console's answer for $what has no id or state; run again, and if it repeats the Console may be another version.",
        )

    private fun newKey(): String = UUID.randomUUID().toString().replace("-", "")

    companion object {
        private const val USAGE = 2
        private const val NOT_SIGNED_IN = 3
        private const val KB = 1024
        private const val SHA_SHOWN = 12
        private const val KEY_LENGTH = 32
        private const val OK = 200
        private const val UNAUTHORIZED = 401
        private const val FORBIDDEN = 403
        private val POLL: Duration = Duration.ofSeconds(2)
        private val FINISHED = setOf("Succeeded", "Failed", "Cancelled", "Superseded")
        private val SHORT_NAME = Regex("^[a-z][a-z0-9-]{0,38}[a-z0-9]$")
        private val RESERVED = setOf("console", "www", "api", "internal")

        /** A short name: 2 to 40 lower-case letters, digits and hyphens, starting with a letter, not ending with a hyphen, not reserved. */
        fun isShortName(name: String): Boolean = SHORT_NAME.matches(name) && !name.startsWith("xn--") && name !in RESERVED
    }
}
