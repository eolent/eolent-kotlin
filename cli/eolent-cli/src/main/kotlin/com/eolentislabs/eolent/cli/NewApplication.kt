package com.eolentislabs.eolent.cli

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.HexFormat
import java.util.Locale
import java.util.UUID

/**
 * `eolent new <Name>`: writes an application from the template in this jar. It never overwrites a file: one that is
 * already the same is `skipped`, one that differs fails the command before anything is written, so the command can be
 * repeated. The launcher it writes carries the version and SHA-256 that the launcher which started this jar verified;
 * a jar started any other way writes no launcher and stops.
 */
internal class NewApplication(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        val name = args.positional.getOrNull(1)
        val problem = problem(name)
        if (problem != null) return failed(problem)
        val pin = launcherPin() ?: return failed(PIN_MISSING)
        val target = if (args.flag("here")) workingDirectory else workingDirectory.resolve(name!!)
        val files = render(name!!, pin)
        refuseForeignEntries(target, files)?.let { return failed(it) }
        val steps = files.map { (path, content) -> step(target, path, content) }
        val conflicts = steps.count { it.status == FAILED }
        if (conflicts > 0) {
            val error = "$conflicts file(s) already exist with other content; nothing was written"
            return Report(COMMAND, ok = false, dryRun = args.dryRun, steps = steps.map(::notWritten), error = error)
        }
        if (!args.dryRun) {
            val written = write(target, files, steps)
            val failure = written.firstOrNull { it.status == FAILED }
            if (failure != null) {
                val error =
                    "could not write ${failure.target}: ${failure.detail}; the files before it are written, a repeat completes it"
                return Report(COMMAND, ok = false, dryRun = false, steps = written, error = error)
            }
        }
        val next =
            buildList {
                if (!args.flag("here")) add("cd $name")
                add("docker compose up -d")
                add("./gradlew bootRun --args='--spring.profiles.active=dev'")
            }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = steps, error = null, next = next)
    }

    private fun problem(name: String?): String? {
        val database = args.option("database") ?: POSTGRESQL
        val tenancy = args.option("tenancy") ?: SINGLE
        val pkg = args.option("package")
        return when {
            name == null -> {
                "give the application's name: eolent new <Name>"
            }

            !name.matches(PASCAL) -> {
                "the name '$name' must be one PascalCase word (letters and digits, a capital first)"
            }

            database !in DATABASES -> {
                "--database is postgresql or mysql, not '$database'"
            }

            tenancy !in TENANCIES -> {
                "--tenancy is single or multi, not '$tenancy'"
            }

            pkg != null && !pkg.matches(PACKAGE) -> {
                "--package '$pkg' is not a Kotlin package name in lower case"
            }

            pkg != null && pkg.split('.').any { it in KEYWORDS } -> {
                "--package '$pkg' has a Kotlin keyword as a part (${pkg.split('.').filter { it in KEYWORDS }.joinToString()})"
            }

            args.positional.size > 2 -> {
                "unexpected '${args.positional[2]}'"
            }

            else -> {
                null
            }
        }
    }

    /** The pin of the launcher that started this jar, when it matches the jar actually running. */
    private fun launcherPin(): Pair<String, String>? {
        val version = System.getProperty("eolent.launcher.version") ?: return null
        val sha = System.getProperty("eolent.launcher.sha256") ?: return null
        val jar = runningJar() ?: return null
        return (version to sha).takeIf { version == CliApp.cliVersion && sha256(jar) == sha }
    }

    /**
     * The folder (the current one with --here, else `<Name>`) must be empty apart from hidden files and folders, a
     * top-level `build/` (what building the application leaves) and the files this command writes, compared by their
     * full paths: a file of one's own under `src/` would otherwise end up compiled into the new application.
     */
    private fun refuseForeignEntries(
        target: Path,
        files: List<Pair<String, ByteArray>>,
    ): String? {
        if (!Files.isDirectory(target)) return null
        val ours = files.map { it.first }.toSet()
        val foreign =
            Files.walk(target).use { paths ->
                paths
                    .filter { Files.isRegularFile(it) }
                    .map { target.relativize(it).toString().replace('\\', '/') }
                    .filter { path ->
                        // Hidden entries are exempt at the top only (.git, .idea): a hidden folder under src/ is still compiled.
                        val top = path.substringBefore('/')
                        !top.startsWith(".") && top !in BUILD_OUTPUT && path !in ours
                    }.sorted()
                    .toList()
            }
        return when {
            foreign.isEmpty() -> {
                null
            }

            else -> {
                "$target must be empty apart from hidden files, build/ and this application's own files; it has " +
                    foreign.take(SHOWN).joinToString() +
                    if (foreign.size > SHOWN) " and ${foreign.size - SHOWN} more" else ""
            }
        }
    }

    private fun render(
        name: String,
        pin: Pair<String, String>,
    ): List<Pair<String, ByteArray>> {
        val values = values(name, pin)
        val database = values.getValue("database")
        val tenancy = values.getValue("tenancy")
        val engine =
            TemplateEngine(
                values,
                setOf(if (database == POSTGRESQL) "PostgreSql" else "MySql", if (tenancy == SINGLE) "Single" else "Multi"),
            )
        val files =
            templateIndex().map { path ->
                val bytes = resource("$TEMPLATES/$path")
                val target = engine.render(path).removeSuffix(".tmpl")
                target to if (path.endsWith(".tmpl")) engine.render(String(bytes, Charsets.UTF_8)).toByteArray() else bytes
            }
        val launcher = TemplateEngine(mapOf("Version" to pin.first, "Sha256" to pin.second))
        return files + ("eolent/Eolent.java" to launcher.render(String(resource(LAUNCHER), Charsets.UTF_8)).toByteArray())
    }

    private fun values(
        name: String,
        pin: Pair<String, String>,
    ): Map<String, String> {
        val lower = name.lowercase(Locale.ROOT)
        val pkg = args.option("package") ?: "com.example.$lower"
        val database = args.option("database") ?: POSTGRESQL
        val tenancy = args.option("tenancy") ?: SINGLE
        val versions = CliApp.buildVersions
        // The tenant of a `single` application is made for it (hub ADR 0017): derived from its package and name, so that
        // a repeated command writes the same id and two applications do not share one. A `multi` application's
        // development tenants are the hub's fixtures' ids.
        val builtIn = UUID.nameUUIDFromBytes("eolent-built-in-tenant:$pkg:$name".toByteArray()).toString()
        return mapOf(
            "Name" to name,
            "name" to lower,
            "Package" to pkg,
            "PackagePath" to pkg.replace('.', '/'),
            "EolentVersion" to pin.first,
            "KotlinVersion" to versions.getValue("kotlin"),
            "SpringBootVersion" to versions.getValue("springBoot"),
            "database" to database,
            "DatabaseTitle" to if (database == POSTGRESQL) "PostgreSQL" else "MySQL",
            "tenancy" to tenancy,
            // What the restore drill looks for in a restored database: a tenant, or in a single deployment (which has no
            // tenants table) the built-in tenant's administrator role, which the host makes at its first start.
            "ProofTable" to if (tenancy == SINGLE) "eolent_identity_role" else "eolent_tenant",
            "ProofWhat" to if (tenancy == SINGLE) "administrator role" else "tenant",
            "BuiltInTenantId" to builtIn,
            "DevTenantId" to if (tenancy == SINGLE) builtIn else DEV_TENANT,
            "DevAdministratorId" to DEV_ADMINISTRATOR,
            "DevSecondTenantId" to DEV_SECOND_TENANT,
            "DevSecondAdministratorId" to DEV_SECOND_ADMINISTRATOR,
            "DevNoRoleUserId" to DEV_NO_ROLE_USER,
            "DevHostAdministratorId" to DEV_HOST_ADMINISTRATOR,
            "DevCursorKey" to random(CURSOR_KEY_BYTES),
            "DevSecretKey" to random(CURSOR_KEY_BYTES),
            "DevJwtSecret" to random(JWT_SECRET_BYTES),
            "dot" to ".",
        )
    }

    private fun step(
        target: Path,
        path: String,
        content: ByteArray,
    ): ReportStep {
        val file = target.resolve(path)
        return when {
            !Files.exists(file) -> ReportStep("edit", path, if (args.dryRun) "planned" else "done")

            // Its keys are made at random, so a second run never writes the same file: the first one stays.
            path in KEPT_ON_REPEAT -> ReportStep("edit", path, "skipped", "kept: holds keys made at random")

            Files.readAllBytes(file).contentEquals(content) -> ReportStep("edit", path, "skipped", "already the same")

            else -> ReportStep("edit", path, FAILED, "exists with other content; not overwritten")
        }
    }

    /** A step that would have been done, reported as not written because a conflict stopped the command. */
    private fun notWritten(step: ReportStep): ReportStep =
        if (step.status == "done") step.copy(status = "planned", detail = "not written: a conflict stopped the command") else step

    /** Writes the files whose step is `done`; a file that cannot be written fails its step and stops the rest. */
    private fun write(
        target: Path,
        files: List<Pair<String, ByteArray>>,
        steps: List<ReportStep>,
    ): List<ReportStep> {
        var failed = false
        return files.zip(steps).map { (file, step) ->
            when {
                step.status != "done" -> {
                    step
                }

                failed -> {
                    step.copy(status = "planned", detail = "not written: an earlier file failed")
                }

                else -> {
                    runCatching {
                        val path = target.resolve(file.first)
                        Files.createDirectories(path.parent)
                        Files.write(path, file.second)
                        if (file.first == "gradlew") path.toFile().setExecutable(true, false)
                        step
                    }.getOrElse { error ->
                        failed = true
                        step.copy(status = FAILED, detail = error.toString())
                    }
                }
            }
        }
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "new"
        const val FAILED = "failed"
        const val POSTGRESQL = "postgresql"
        const val SINGLE = "single"
        const val TEMPLATES = "META-INF/eolent/templates/application"
        const val LAUNCHER = "META-INF/eolent/launcher/Eolent.java"
        const val CURSOR_KEY_BYTES = 32
        const val JWT_SECRET_BYTES = 48
        const val SHOWN = 5

        // The development tenant and administrator: the ids of the hub's example fixtures, so the conformance suite's
        // fixture files fit a generated application.
        const val DEV_TENANT = "6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10"
        const val DEV_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000a"
        const val DEV_SECOND_TENANT = "c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f"
        const val DEV_SECOND_ADMINISTRATOR = "0192f000-0000-7000-8000-00000000000b"
        const val DEV_NO_ROLE_USER = "0192f000-0000-7000-8000-0000000000a1"
        const val DEV_HOST_ADMINISTRATOR = "0192f000-0000-7000-8000-0000000000f0"
        const val PIN_MISSING =
            "eolent new writes the launcher pinned to the jar that runs it, so it must be started by the Eolent launcher " +
                "(java Eolent.java new ...); this jar was started another way, or does not match the launcher's pin"

        val DATABASES = setOf(POSTGRESQL, "mysql")
        val TENANCIES = setOf(SINGLE, "multi")
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")

        // Kotlin's hard keywords (and `java`, which the JVM refuses as a package's first part): not allowed as a part.
        val KEYWORDS =
            setOf(
                "as",
                "break",
                "class",
                "continue",
                "do",
                "else",
                "false",
                "for",
                "fun",
                "if",
                "in",
                "interface",
                "is",
                "null",
                "object",
                "package",
                "return",
                "super",
                "this",
                "throw",
                "true",
                "try",
                "typealias",
                "typeof",
                "val",
                "var",
                "when",
                "while",
                "java",
            )
        val PACKAGE = Regex("^[a-z][a-z0-9_]*(\\.[a-z][a-z0-9_]*)*$")
        val KEPT_ON_REPEAT =
            setOf(
                "src/main/resources/application-dev.properties",
                "src/main/resources/application-local-idp.properties",
            )

        /** What building the generated application leaves next to its files; a repeated --here run accepts it. */
        val BUILD_OUTPUT = setOf("build")
        val secureRandom = SecureRandom()

        fun random(bytes: Int): String = Base64.getEncoder().encodeToString(ByteArray(bytes).also(secureRandom::nextBytes))

        fun resource(path: String): ByteArray =
            NewApplication::class.java.classLoader
                .getResourceAsStream(path)
                ?.use { it.readAllBytes() }
                ?: error("$path is not in the jar")

        fun templateIndex(): List<String> = String(resource("$TEMPLATES/index.txt"), Charsets.UTF_8).lines().filter { it.isNotBlank() }

        fun runningJar(): Path? =
            runCatching {
                Path.of(
                    NewApplication::class.java.protectionDomain.codeSource.location
                        .toURI(),
                )
            }.getOrNull()
                ?.takeIf { Files.isRegularFile(it) }

        fun sha256(file: Path): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)))
    }
}
