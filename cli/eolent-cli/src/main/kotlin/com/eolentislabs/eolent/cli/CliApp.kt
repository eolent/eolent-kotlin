package com.eolentislabs.eolent.cli

import java.io.PrintStream
import java.nio.file.Path
import java.util.Properties

/**
 * The commands of `eolent` for the Kotlin stack. Exit codes: 0 done, 1 a step failed, 2 the command line is wrong. With
 * `--json` the only output on stdout is one [Report]; with `--dry-run` nothing is changed and the report lists what would
 * be done. Every command is idempotent: a step that is already done is `skipped`.
 */
class CliApp(
    private val out: PrintStream,
    private val err: PrintStream,
) {
    fun run(
        words: List<String>,
        workingDirectory: Path,
    ): Int {
        val args = Args.parse(words)
        val report =
            when {
                args.problem != null -> {
                    usageError(args, args.problem)
                }

                args.positional.isEmpty() && args.help -> {
                    help(args)
                }

                args.positional.isEmpty() -> {
                    usageError(args, "no command given")
                }

                else -> {
                    when (args.positional.first()) {
                        "help" -> help(args)
                        "version" -> version(args, workingDirectory)
                        else -> usageError(args, "unknown command '${args.positional.first()}'")
                    }
                }
            }
        write(report, args.json)
        return when {
            report.ok -> 0
            report.command == USAGE_ERROR -> 2
            else -> 1
        }
    }

    private fun help(args: Args): Report {
        if (!args.json) out.print(USAGE)
        return Report("help", ok = true, dryRun = args.dryRun, steps = emptyList(), error = null)
    }

    private fun version(
        args: Args,
        workingDirectory: Path,
    ): Report {
        val pin = System.getProperty("eolent.launcher.sha256")
        val pinned = System.getProperty("eolent.launcher.version")
        // A launcher pinned to one version that started a jar of another would mean a broken cache or repository.
        val matches = pinned == null || pinned == cliVersion
        val launcher = pin?.let { "started by the launcher pinned to $pinned, SHA-256 $it" }
        val steps =
            listOf(
                ReportStep("check", "eolent-cli $cliVersion", if (matches) "done" else "failed", launcher),
                ReportStep("check", workingDirectory.toString(), "done", "working directory"),
            )
        val error = if (matches) null else "the launcher is pinned to $pinned but started eolent-cli $cliVersion"
        return Report("version", ok = matches, dryRun = args.dryRun, steps = steps, error = error)
    }

    private fun usageError(
        args: Args,
        problem: String,
    ) = Report(USAGE_ERROR, ok = false, dryRun = args.dryRun, steps = emptyList(), error = "$problem; see `eolent help`")

    private fun write(
        report: Report,
        json: Boolean,
    ) {
        if (json) {
            out.println(report.toJson())
        } else {
            val text = report.toText()
            (if (report.ok) out else err).print(text)
        }
    }

    companion object {
        private const val USAGE_ERROR = "usage"

        /** The version of this jar, written at build time; the same as every Eolent artifact of the release. */
        val cliVersion: String by lazy {
            val properties = Properties()
            CliApp::class.java.getResourceAsStream("/META-INF/eolent/cli/version.properties")?.use(properties::load)
            properties.getProperty("version") ?: "unknown"
        }

        private val USAGE =
            """
            eolent <command> [--json] [--dry-run]

              help       This text.
              version    The version of the command line, and the launcher's pin when started by it.

            Commands that create and change an application (new, module add, entity add, migrations, web, mcp) come
            with the next releases. Every command takes --json (one JSON report on stdout) and --dry-run (change
            nothing, list the steps). Exit codes: 0 done, 1 a step failed, 2 the command line is wrong.

            """.trimIndent()
    }
}

/** The command line split into words, the common options and the first problem found. */
internal data class Args(
    val positional: List<String>,
    val json: Boolean,
    val dryRun: Boolean,
    val help: Boolean,
    val problem: String?,
) {
    companion object {
        private val flags = setOf("--json", "--dry-run", "--help")

        fun parse(words: List<String>): Args {
            val unknown = words.firstOrNull { it.startsWith("--") && it !in flags }
            return Args(
                positional = words.filterNot { it.startsWith("--") },
                json = "--json" in words,
                dryRun = "--dry-run" in words,
                help = "--help" in words,
                problem = unknown?.let { "unknown option $it" },
            )
        }
    }
}
