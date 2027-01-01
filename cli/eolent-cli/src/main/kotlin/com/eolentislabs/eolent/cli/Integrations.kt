package com.eolentislabs.eolent.cli

import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.util.Locale

/** What `job add` and `client add` share: the module named by --module, its manifest, and the plan of files. */
private class InModule(
    val module: ModuleNames,
    val manifest: ObjectNode,
    val plan: FilePlan,
)

private fun inModule(
    args: Args,
    workingDirectory: Path,
): Pair<InModule?, String?> {
    val name = args.option("module") ?: return null to "give the module: --module <Module>"
    if (!name.matches(PASCAL)) return null to "the module name '$name' must be PascalCase"
    val app = Application.at(workingDirectory) ?: return null to Application.NOT_AN_APPLICATION
    val module = ModuleNames(name, app)
    val manifest =
        Manifests.read(module.manifest)
            ?: return null to "there is no module $name (no ${workingDirectory.relativize(module.manifest)}): eolent module add $name first"
    return InModule(module, manifest, FilePlan(workingDirectory, args.dryRun)) to null
}

private val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
private val NODES = JsonNodeFactory.instance

private fun addOnce(
    array: ArrayNode,
    item: ObjectNode,
) {
    if (array.none { it["name"]?.asString() == item["name"]?.asString() }) array.add(item)
}

/**
 * `eolent job add <Name> --module <Module> [--tenancy perTenant|host|boundTenant] [--cron "<five fields>"]
 * [--time-zone <IANA>] [--calendar <calendar>] [--no-run-permission] [--queue]`: a background job (hub `spec/jobs.md`): its class
 * in the application layer, its registration in the api layer, its manifest entry with a run permission, and a test.
 * With `--queue` a queued job (spec/jobs.md section 9), which runs the entries that code adds.
 */
internal class JobAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        val given = args.positional.getOrNull(2) ?: return failed("give the job's name: eolent job add <Name> --module <Module>")
        val (context, contextProblem) = inModule(args, workingDirectory)
        if (contextProblem != null) return failed(contextProblem)
        val (module, manifest, plan) = Triple(context!!.module, context.manifest, context.plan)
        val name = if (given.startsWith("${module.pascal}.")) given else "${module.pascal}.$given"
        val tenancy = args.option("tenancy") ?: "perTenant"
        val cron = args.option("cron")
        val zone = args.option("time-zone") ?: "UTC"
        val calendar = args.option("calendar")
        val queue = args.flag("queue")
        val problem = queueProblem(queue, tenancy) ?: problem(given, name, tenancy, cron, zone, calendar)
        if (problem != null) return failed(problem)
        val host = tenancy == "host"
        val runPermission = runPermission(module, host)
        val jobClass = name.removePrefix("${module.pascal}.").split('.').joinToString("") + "Job"
        val values =
            module.values() +
                mapOf(
                    "JobName" to name,
                    "JobClass" to jobClass,
                    "jobBean" to jobClass.replaceFirstChar { it.lowercase(Locale.ROOT) },
                    "Tenancy" to tenancy,
                    "Cron" to cron.orEmpty().trim(),
                    "TimeZone" to zone,
                )
        val flags = setOfNotNull("Host".takeIf { host }, "Tenant".takeIf { !host }, "Scheduled".takeIf { cron != null })
        plan.template(if (queue) "queued-job" else "job", TemplateEngine(values, flags))
        wireJobs(plan)
        if (queue) wireEntries(plan, module)
        addJob(manifest, module, name, tenancy, cron?.trim(), zone, calendar, runPermission, queue)
        plan.change(
            workingDirectory.relativize(module.manifest).toString(),
            Manifests.text(manifest),
            "the job $name and its run permission",
        )
        plan.commit(COMMAND)?.let { return it }
        val next = if (queue) queueNext(name, jobClass, runPermission!!) else loopNext(name, jobClass, runPermission, host)
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    // A queued job runs one entry at a time, added by code: it has no times of its own, is always of a tenant, and a failed
    // entry is run again with its run permission.
    private fun queueProblem(
        queue: Boolean,
        tenancy: String,
    ): String? =
        when {
            !queue -> {
                null
            }

            args.option("cron") != null || args.option("time-zone") != null || args.option("calendar") != null -> {
                "a queued job has no schedule: it runs one entry at a time, as code adds them; leave out --cron, " +
                    "--time-zone and --calendar"
            }

            tenancy == "host" -> {
                "a queued job is of a tenant: --tenancy is perTenant (the default) or boundTenant with --queue"
            }

            args.flag("no-run-permission") -> {
                "a queued job needs its run permission, which runs a failed entry again: leave out --no-run-permission"
            }

            else -> {
                null
            }
        }

    private fun runPermission(
        module: ModuleNames,
        host: Boolean,
    ): String? =
        when {
            args.flag("no-run-permission") -> null
            host -> "${module.pascal}.HostJobs.Run"
            else -> "${module.pascal}.Jobs.Run"
        }

    private fun loopNext(
        name: String,
        jobClass: String,
        runPermission: String?,
        host: Boolean,
    ): List<String> =
        listOfNotNull(
            "write the job's work in $jobClass: through the module's use cases, safe to run again for the same occurrence",
            runPermission?.let { "grant $it to the roles that may start the job by hand" },
            if (host) {
                "start it by hand: POST /api/v1/host-jobs/$name/actions/run with an Idempotency-Key header; read the run at " +
                    "GET /api/v1/host-job-runs/{hostJobRunId} (Jobs.HostRuns.Read)"
            } else {
                "start it by hand: POST /api/v1/jobs/$name/actions/run with an Idempotency-Key header; read the run at " +
                    "GET /api/v1/job-runs/{jobRunId} (Jobs.Runs.Read)"
            },
            "./gradlew build",
        )

    private fun queueNext(
        name: String,
        jobClass: String,
        runPermission: String,
    ): List<String> =
        listOf(
            "write what one entry does in $jobClass: through the module's use cases, safe to run again for the same key",
            "add an entry where the change happens: take JobEntries (com.eolentislabs.eolent.jobs.contracts) in the use case " +
                "and call entries.add($jobClass.NAME, key) inside its unit of work; the entry is saved with the change or " +
                "not at all. The key says what to work on (the record's id); it must not hold personal data or a secret",
            "grant $runPermission to the roles that may run a failed entry again: POST /api/v1/job-runs/{jobRunId}/actions/retry, " +
                "or all failed entries with POST /api/v1/jobs/$name/actions/retry-failed",
            "each entry is a run with its key: list them with GET /api/v1/job-runs and read one with " +
                "GET /api/v1/job-runs/{jobRunId}; both need Jobs.Runs.Read",
            "./gradlew build",
        )

    // The module's use cases add the entries, so its application layer needs the port JobEntries (eolent-jobs-contracts).
    private fun wireEntries(
        plan: FilePlan,
        module: ModuleNames,
    ) {
        val catalog = "gradle/libs.versions.toml"
        addLine(
            plan,
            catalog,
            "eolent-jobs-contracts = { module = \"com.eolentislabs.eolent:eolent-jobs-contracts\", version.ref = \"eolent\" }",
            "eolent-jobs-contracts",
        ) { it.startsWith("eolent-kernel-web = ") }
        addLine(
            plan,
            "modules/${module.kebab}/${module.kebab}-application/build.gradle.kts",
            "    api(libs.eolent.jobs.contracts)",
            "the port JobEntries",
        ) { it.trim() == "api(libs.eolent.kernel)" }
    }

    // Adds [line] to the file after the line [anchor] names; a file that cannot be read or has no such line is a skipped
    // step that names the line. A file an earlier step of the plan changes is not read again.
    private fun addLine(
        plan: FilePlan,
        path: String,
        line: String,
        what: String,
        anchor: (String) -> Boolean,
    ) {
        val text =
            plan.planned(path)?.toString(Charsets.UTF_8)
                ?: workingDirectory
                    .resolve(path)
                    .takeIf { Files.isRegularFile(it) }
                    ?.let(Files::readString)
                    .orEmpty()
        val lines = text.lines()
        if (line in lines) return
        val at = lines.indexOfFirst(anchor)
        if (at < 0) {
            plan.steps += ReportStep("edit", path, "skipped", "the jobs module needs this line, which is not there: ${line.trim()}")
            return
        }
        plan.edit(
            path,
            lines
                .toMutableList()
                .apply { add(at + 1, line) }
                .joinToString("\n")
                .toByteArray(),
            what,
        )
    }

    /**
     * The jobs module in the host (`eolent-jobs`, which runs, schedules and records the jobs): `eolent new` installs it, so
     * this only puts back a line an application lost; a build it cannot read is a failed step that names the line.
     */
    private fun wireJobs(plan: FilePlan) {
        // A build this cannot read is left alone: the step says which line the host needs.
        fun byHand(
            path: String,
            line: String,
        ) {
            plan.steps += ReportStep("edit", path, "skipped", "the jobs module needs this line, which is not there: ${line.trim()}")
        }
        val catalog = "gradle/libs.versions.toml"
        val catalogText =
            workingDirectory
                .resolve(catalog)
                .takeIf { Files.isRegularFile(it) }
                ?.let(Files::readString)
                .orEmpty()
        val line = "eolent-jobs = { module = \"com.eolentislabs.eolent:eolent-jobs\", version.ref = \"eolent\" }"
        if (catalogText.lines().none { it.startsWith("eolent-jobs = ") }) {
            val anchor = catalogText.lines().indexOfFirst { it.startsWith("eolent-kernel-web = ") }
            if (anchor < 0) {
                byHand(catalog, line)
            } else {
                plan.change(
                    catalog,
                    catalogText
                        .lines()
                        .toMutableList()
                        .apply { add(anchor + 1, line) }
                        .joinToString("\n")
                        .toByteArray(),
                    "eolent-jobs",
                )
            }
        }
        val build = "build.gradle.kts"
        val buildText =
            workingDirectory
                .resolve(build)
                .takeIf { Files.isRegularFile(it) }
                ?.let(Files::readString)
                .orEmpty()
        val dependency = "    implementation(libs.eolent.jobs)"
        if (dependency in buildText.lines()) return
        val anchor = buildText.lines().indexOfFirst { it.trim() == "implementation(libs.eolent.kernel.web)" }
        if (anchor < 0) return byHand(build, dependency)
        plan.change(
            build,
            buildText
                .lines()
                .toMutableList()
                .apply {
                    add(anchor + 1, dependency)
                }.joinToString("\n")
                .toByteArray(),
            "the jobs module",
        )
    }

    @Suppress("LongParameterList")
    private fun problem(
        given: String,
        name: String,
        tenancy: String,
        cron: String?,
        zone: String,
        calendar: String?,
    ): String? =
        when {
            !name.matches(JOB_NAME) -> {
                "the job name '$given' must be PascalCase segments separated by dots, for example Cnb.Load"
            }

            tenancy !in TENANCIES -> {
                "--tenancy is perTenant, host or boundTenant, not '$tenancy'"
            }

            // Single spaces only, as the manifest schema and JobSchedule read it: no doubled space, tab or other whitespace.
            cron != null && !cron.trim().matches(CRON_SHAPE) -> {
                "--cron has five fields separated by single spaces: minute hour day-of-month month day-of-week"
            }

            zone !in ZoneId.getAvailableZoneIds() -> {
                "--time-zone '$zone' is not an IANA time zone name"
            }

            calendar != null &&
                !calendar.matches(
                    CALENDAR,
                )
            -> {
                "--calendar '$calendar' is not a calendar name (workingDays, workingDays:CZ, ...)"
            }

            cron == null && (
                args.option(
                    "time-zone",
                ) != null || calendar != null
            ) -> {
                "--time-zone and --calendar belong to a schedule: give --cron"
            }

            else -> {
                null
            }
        }

    @Suppress("LongParameterList")
    private fun addJob(
        manifest: ObjectNode,
        module: ModuleNames,
        name: String,
        tenancy: String,
        cron: String?,
        zone: String,
        calendar: String?,
        runPermission: String?,
        queue: Boolean,
    ) {
        if (runPermission != null) {
            val group = runPermission.substringBeforeLast('.')
            val permissions = manifest.withArray("permissions")
            val scope = if (tenancy == "host") "host" else null
            addOnce(
                permissions,
                NODES
                    .objectNode()
                    .put("name", group)
                    .put(
                        "displayName",
                        if (scope !=
                            null
                        ) {
                            "Host jobs"
                        } else {
                            "Jobs"
                        },
                    ).also { if (scope != null) it.put("scope", scope) },
            )
            addOnce(
                permissions,
                NODES
                    .objectNode()
                    .put("name", runPermission)
                    .put("displayName", "Start ${module.pascal}'s jobs by hand")
                    .put("parent", group)
                    .also { if (scope != null) it.put("scope", scope) },
            )
        }
        val job = NODES.objectNode().put("name", name).put("tenancy", tenancy)
        if (queue) job.put("queue", true)
        if (cron != null) {
            job
                .putObject("schedule")
                .put("cron", cron)
                .put("timeZone", zone)
                .also { if (calendar != null) it.put("calendar", calendar) }
        }
        if (runPermission != null) job.put("runPermission", runPermission)
        addOnce(manifest.withArray("jobs"), job)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "job add"

        // Five fields, single spaces between them.
        val CRON_SHAPE = Regex("[^\\s]+( [^\\s]+){4}")
        val TENANCIES = setOf("perTenant", "host", "boundTenant")
        val JOB_NAME = Regex("^[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)+$")
        val CALENDAR = Regex("^[a-z][A-Za-z0-9]*(:[A-Za-z0-9-]+)?$")
    }
}

/**
 * `eolent client add <Service> --module <Module> [--base-address <https address>] [--auth none|key|bearer|basic] [--header <name>]`:
 * a client of an outside service (`docs/integrations.md`): its interface in the application layer, its implementation on
 * EolentHttpClients in the infrastructure layer, its registration, the setting of its base address and, with `--auth`,
 * the settings of its credential, which the kernel sends (hub plan `docs/plans/outgoing-client-auth.md`), and a test
 * against recorded answers.
 */
internal class ClientAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        val service = args.positional.getOrNull(2) ?: return failed("give the service: eolent client add <Service> --module <Module>")
        val (context, contextProblem) = inModule(args, workingDirectory)
        if (contextProblem != null) return failed(contextProblem)
        val (module, manifest, plan) = Triple(context!!.module, context.manifest, context.plan)
        val auth = args.option("auth") ?: "none"
        val base = args.option("base-address")
        val header = args.option("header") ?: "X-Api-Key"
        val problem = problem(service, auth, base, header)
        if (problem != null) return failed(problem)
        val credential = auth != "none"
        val baseSetting = "${module.pascal}.$service.BaseAddress"
        val keySetting = "${module.pascal}.$service." + if (auth == "basic") "Password" else "ApiKey"
        val userSetting = "${module.pascal}.$service.User"
        val values =
            module.values() +
                mapOf(
                    "Service" to service,
                    "BaseSetting" to baseSetting,
                    "KeySetting" to keySetting,
                    "UserSetting" to userSetting,
                    "AuthOption" to authOption(auth, keySetting, userSetting, header),
                    "CredentialText" to credentialText(auth, header),
                    "SentHeader" to if (auth == "key") header else "Authorization",
                    "SentValue" to sentValue(auth),
                    "clientName" to "${module.kebab}-${EntityNames.words(service).joinToString("-")}",
                    "clientBean" to service.replaceFirstChar { it.lowercase(Locale.ROOT) } + "Client",
                )
        val flags = setOfNotNull("Credential".takeIf { credential }, "Basic".takeIf { auth == "basic" })
        plan.template("client", TemplateEngine(values, flags))
        addSettings(
            manifest,
            service,
            base,
            baseSetting,
            keySetting.takeIf { credential },
            userSetting.takeIf { auth == "basic" },
            credentialText(auth, header),
        )
        plan.change(workingDirectory.relativize(module.manifest).toString(), Manifests.text(manifest), "the settings of $service")
        wireHttp(plan, module)
        plan.commit(COMMAND)?.let { return it }
        val next =
            listOfNotNull(
                "write the calls in ${service}Client and Http${service}Client: each names what to look up, never an address",
                "set $baseSetting for the deployment".takeIf { base == null },
                (
                    "set the secret setting $keySetting" + (if (auth == "basic") " and the setting $userSetting" else "") +
                        " (the settings module's operations): the kernel sends it to the base address only"
                ).takeIf { credential },
                "./gradlew build",
            )
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    private fun problem(
        service: String,
        auth: String,
        base: String?,
        header: String,
    ): String? =
        when {
            !service.matches(PASCAL) -> "the service '$service' must be one PascalCase word, for example Cnb"
            auth !in setOf("none", "key", "bearer", "basic") -> "--auth is none, key, bearer or basic, not '$auth'"
            base != null && !base.startsWith("https://") -> "--base-address is an absolute https address"
            !header.matches(HEADER) -> "--header '$header' is not a header name"
            args.option("header") != null && auth != "key" -> "--header names the header of the API key: give --auth key"
            else -> null
        }

    // The Kotlin expression of the client's authentication option.
    private fun authOption(
        auth: String,
        keySetting: String,
        userSetting: String,
        header: String,
    ): String =
        when (auth) {
            "key" -> "OutgoingAuthentication.ApiKeyHeader(\"$keySetting\", \"$header\")"
            "bearer" -> "OutgoingAuthentication.Bearer(\"$keySetting\")"
            "basic" -> "OutgoingAuthentication.Basic(\"$userSetting\", \"$keySetting\")"
            else -> "OutgoingAuthentication.None"
        }

    private fun credentialText(
        auth: String,
        header: String,
    ): String =
        when (auth) {
            "key" -> "in the header $header"
            "bearer" -> "as Authorization: Bearer"
            "basic" -> "with the user as Authorization: Basic"
            else -> ""
        }

    // What the generated test expects the recorded service to receive for the test values (test-user, test-key).
    private fun sentValue(auth: String): String =
        when (auth) {
            "bearer" -> {
                "Bearer test-key"
            }

            "basic" -> {
                "Basic " +
                    java.util.Base64
                        .getEncoder()
                        .encodeToString("test-user:test-key".toByteArray())
            }

            else -> {
                "test-key"
            }
        }

    // The settings of the client: its base address, and with a credential its settings.
    @Suppress("LongParameterList") // One value per setting the command may add.
    private fun addSettings(
        manifest: ObjectNode,
        service: String,
        base: String?,
        baseSetting: String,
        keySetting: String?,
        userSetting: String?,
        sent: String,
    ) {
        val settings = manifest.withArray("settings")
        addOnce(
            settings,
            NODES
                .objectNode()
                .put("name", baseSetting)
                .put("valueType", "string")
                .put("description", "The base address of $service.")
                .put("default", base ?: "https://${service.lowercase(Locale.ROOT)}.example.invalid")
                // The deployment's, never a tenant's: the credentials go where it points (hub ADR 0022 decision 5).
                .put("scope", "global"),
        )
        if (userSetting != null) {
            addOnce(
                settings,
                NODES
                    .objectNode()
                    .put("name", userSetting)
                    .put("valueType", "string")
                    .put("description", "The user the application signs in to $service with.")
                    .put("scope", "tenant"),
            )
        }
        if (keySetting != null) {
            val what = if (userSetting != null) "password" else "API key"
            addOnce(
                settings,
                NODES
                    .objectNode()
                    .put(
                        "name",
                        keySetting,
                    ).put("valueType", "secret")
                    .put("description", "The $what of $service, sent by the kernel $sent to the base address only.")
                    .put("scope", "tenant"),
            )
        }
    }

    // The client is in the infrastructure layer, which then needs eolent-kernel-http; the catalog gets its line.
    private fun wireHttp(
        plan: FilePlan,
        module: ModuleNames,
    ) {
        val catalog = "gradle/libs.versions.toml"
        val catalogText = workingDirectory.resolve(catalog).takeIf { Files.isRegularFile(it) }?.let(Files::readString)
        if (catalogText == null) return plan.fail(catalog, "$catalog is missing")
        val line = "eolent-kernel-http = { module = \"com.eolentislabs.eolent:eolent-kernel-http\", version.ref = \"eolent\" }"
        if (line !in catalogText.lines()) {
            val anchor = catalogText.lines().indexOfFirst { it.startsWith("eolent-kernel-web = ") }
            if (anchor < 0) return plan.fail(catalog, "$catalog has no eolent-kernel-web line: add this line by hand: $line")
            plan.change(
                catalog,
                catalogText
                    .lines()
                    .toMutableList()
                    .apply {
                        add(anchor + 1, line)
                    }.joinToString("\n")
                    .toByteArray(),
                "eolent-kernel-http",
            )
        }
        val build = "modules/${module.kebab}/${module.kebab}-infrastructure/build.gradle.kts"
        val buildText = workingDirectory.resolve(build).takeIf { Files.isRegularFile(it) }?.let(Files::readString)
        if (buildText == null) return plan.fail(build, "$build is missing")
        // api: the client's constructor takes EolentHttpClients, which the api layer's configuration passes in.
        val dependency = "    api(libs.eolent.kernel.http)"
        if (dependency in buildText.lines()) return
        val at = buildText.lines().indexOfLast { it.trim() == "}" }
        if (at < 0) return plan.fail(build, "$build has no dependencies block: add this line by hand: $dependency")
        plan.change(
            build,
            buildText
                .lines()
                .toMutableList()
                .apply { add(at, dependency) }
                .joinToString("\n")
                .toByteArray(),
            "eolent-kernel-http",
        )
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "client add"
        val HEADER = Regex("^[A-Za-z][A-Za-z0-9-]*$")
    }
}
