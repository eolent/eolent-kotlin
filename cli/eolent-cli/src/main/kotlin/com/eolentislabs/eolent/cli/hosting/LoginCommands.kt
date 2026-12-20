package com.eolentislabs.eolent.cli.hosting

import com.eolentislabs.eolent.cli.Report
import com.eolentislabs.eolent.cli.ReportStep
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** `eolent login`, `eolent login status` and `eolent logout`: the person's sign-ins at hosting Consoles. */
internal class LoginCommands(
    private val environment: HostingEnvironment,
) {
    private val store = CredentialStore(environment)
    private val credentials: String get() = environment.homeFolder.resolve("credentials.json").toString()

    fun login(
        serverAddress: String,
        dryRun: Boolean,
    ): Report {
        val server = CredentialStore.normalize(serverAddress)
        if (dryRun) {
            return Report(
                "login",
                ok = true,
                dryRun = true,
                steps =
                    listOf(
                        ReportStep("check", "$server/api/v1/cli/configuration", "planned"),
                        ReportStep(
                            "run",
                            "sign in at the identity provider with the device flow (a code and an address are shown)",
                            "planned",
                        ),
                        ReportStep("edit", credentials, "planned"),
                    ),
                error = null,
            )
        }
        val steps = mutableListOf<ReportStep>()
        return try {
            val login = DeviceLogin.run(environment, server)
            steps += ReportStep("check", "$server/api/v1/cli/configuration", "done")
            steps += ReportStep("run", "sign in at the identity provider with the device flow", "done")
            store.save(login)
            steps += ReportStep("edit", credentials, "done", "readable by you alone; renewed without asking until the provider ends it")
            Report("login", ok = true, dryRun = false, steps = steps, error = null, next = listOf("eolent deploy"))
        } catch (exception: LoginException) {
            steps += ReportStep("run", "sign in at $server", "failed", exception.message)
            Report("login", ok = false, dryRun = false, steps = steps, error = exception.message)
        } catch (exception: IOException) {
            val message = "$server could not be reached (${exception.message})."
            steps += ReportStep("check", server, "failed", message)
            Report("login", ok = false, dryRun = false, steps = steps, error = message)
        }
    }

    /** Where the person is signed in: read from the credentials file only, never from a Console, and never with a token in it. */
    fun status(): Report =
        try {
            val all = store.all()
            val now = environment.now()
            val steps = all.map { ReportStep("check", it.server, "done", describe(it, now)) }.toMutableList()
            if (!environment.variable("EOLENT_TOKEN").isNullOrEmpty()) {
                steps += ReportStep("check", "EOLENT_TOKEN", "done", "set: it is used instead of a stored sign-in")
            }
            val nobody = steps.isEmpty()
            Report(
                "login status",
                ok = true,
                dryRun = false,
                steps = steps,
                error = if (nobody) "Not signed in. Run `eolent login <console address>`." else null,
                next = if (nobody) listOf("eolent login <console address>") else null,
            )
        } catch (exception: LoginException) {
            Report("login status", ok = false, dryRun = false, steps = emptyList(), error = exception.message)
        }

    fun logout(
        server: String?,
        dryRun: Boolean,
    ): Report =
        try {
            val all = store.all()
            val target = server?.let { CredentialStore.normalize(it) } ?: all.singleOrNull()?.server
            when {
                target == null -> {
                    val error =
                        if (all.isEmpty()) {
                            "Not signed in anywhere."
                        } else {
                            "Signed in at several Consoles: give the address of the one to leave (${all.joinToString { it.server }})."
                        }
                    Report("logout", ok = false, dryRun = dryRun, steps = emptyList(), error = error)
                }

                store.find(target) == null -> {
                    Report(
                        "logout",
                        ok = true,
                        dryRun = dryRun,
                        steps = listOf(ReportStep("edit", credentials, "skipped", "not signed in at $target")),
                        error = null,
                    )
                }

                dryRun -> {
                    Report(
                        "logout",
                        ok = true,
                        dryRun = true,
                        steps = listOf(ReportStep("edit", credentials, "planned", "forget the sign-in at $target")),
                        error = null,
                    )
                }

                else -> {
                    store.remove(target)
                    val detail = "forgot the sign-in at $target (the tokens at the provider are not revoked)"
                    Report(
                        "logout",
                        ok = true,
                        dryRun = false,
                        steps = listOf(ReportStep("edit", credentials, "done", detail)),
                        error = null,
                    )
                }
            }
        } catch (exception: LoginException) {
            Report("logout", ok = false, dryRun = dryRun, steps = emptyList(), error = exception.message)
        }

    private fun describe(
        login: StoredLogin,
        now: Instant,
    ): String {
        val renewal = if (login.refreshToken == null) null else "renewed when used"
        return if (login.expiresAt.isAfter(now)) {
            "signed in; the access token ends ${FORMAT.format(login.expiresAt)}" +
                (renewal?.let { ", $it" } ?: " (no refresh token: sign in again then)")
        } else {
            "the access token has ended" + (renewal?.let { "; $it" } ?: ": sign in again")
        }
    }

    private companion object {
        val FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss'Z'").withZone(ZoneOffset.UTC)
    }
}
