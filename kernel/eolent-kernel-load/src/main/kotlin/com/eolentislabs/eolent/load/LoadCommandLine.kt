package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import org.springframework.context.ApplicationContext
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import java.io.IOException
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** Where the commands of a load program write, and what they read from their surroundings. */
public class LoadTerminal(
    /** Where the answer goes. */
    public val output: Appendable = System.out as PrintStream,
    /** One line typed at a confirmation; null at the end of the input. */
    public val input: () -> String? = ::readlnOrNull,
    /** Whether a person can be asked. Without one, a change that needs a yes needs its option. */
    public val interactive: Boolean = System.console()?.isTerminal == true,
    /** Reads an environment variable. */
    public val variable: (String) -> String? = System::getenv,
    /** Where a question goes when the answer is JSON, so that [output] holds the answer only. */
    public val questions: Appendable = System.err,
)

private class Command(
    val name: String,
    val mapping: Path,
    val tenant: String?,
    val folder: Path?,
    val asJson: Boolean,
    val dryRun: Boolean,
    val overwrite: Set<String>,
    val flags: Set<String>,
    val historyRetention: Duration?,
)

private class Answer(
    val ok: Boolean,
    val result: Any,
    val text: String,
)

private class Usage(
    val problem: String,
) : RuntimeException(problem)

/**
 * The commands of a load program: `plan`, `duplicates`, `run`, `check` and `close` (hub `spec/load.md` section 1). The
 * load program of an application starts it ([LoadProgram]) and hands its arguments to [run]. Exit code 0 done, 1
 * refused, failed or a check that did not pass, 2 a wrong command line.
 */
public object LoadCommandLine {
    /** The environment variable that names the tenant, when `--tenant` does not. */
    public const val TENANT_VARIABLE: String = "EOLENT_LOAD_TENANT"

    private val USAGE =
        """
        plan | duplicates | run | check | close
          [--mapping load/mapping.json] [--tenant <id>] [--folder <folder with table.json files>] [--json] [--dry-run] [--verbose]
          run:   [--overwrite <Module.Entity>]... [--delete-gone] [--confirm-changes] [--reopen] [--history-retention-days <n>]
          plan:  [--history-retention-days <n>]
          close: [--confirm]
        The old database is named by EOLENT_LOAD_SOURCE, the load key by EOLENT_LOAD_KEY (run), the tenant by --tenant or EOLENT_LOAD_TENANT.
        """.trimIndent()

    private const val RETENTION = "history-retention-days"
    private val VALUED = setOf("mapping", "tenant", "folder")
    private val SWITCHES = setOf("json", "dry-run", "verbose")

    private val OPTIONS =
        mapOf(
            "plan" to setOf(RETENTION),
            "duplicates" to emptySet(),
            "run" to setOf("overwrite", "delete-gone", "confirm-changes", "reopen", RETENTION),
            "check" to emptySet(),
            "close" to setOf("confirm"),
        )

    private val MAPPER: JsonMapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()

    /** Runs one command line against the started load program and returns its exit code. */
    public fun run(
        application: ApplicationContext,
        args: Array<String>,
        terminal: LoadTerminal = LoadTerminal(),
    ): Int {
        val command =
            try {
                parse(args)
            } catch (usage: Usage) {
                terminal.line(usage.problem + "\n" + USAGE)
                return WRONG_COMMAND_LINE
            }
        return try {
            val answer = execute(application, command, terminal)
            terminal.line(
                if (command.asJson) {
                    json(command, answer.ok, "result", answer.result)
                } else {
                    answer.text.trimEnd() + dryRunNote(command, answer.ok)
                },
            )
            if (answer.ok) DONE else NOT_DONE
        } catch (interrupted: InterruptedException) {
            throw interrupted
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: Exception,
        ) {
            failed(command, terminal, failure)
        }
    }

    // A failed check takes a pass away, dry run or not.
    private fun dryRunNote(
        command: Command,
        ok: Boolean,
    ): String =
        when {
            !command.dryRun -> ""
            command.name == "check" && !ok -> "\nDry run: no report was written, and a pass of an earlier check no longer counts."
            else -> "\nDry run: nothing was changed."
        }

    private fun failed(
        command: Command,
        terminal: LoadTerminal,
        failure: Exception,
    ): Int {
        // The messages of these are written by the tool or name a file; any other can repeat a value.
        val own = failure is LoadRefusedException || failure is LoadFailedException || failure is IOException
        val error = if (own) failure.message.orEmpty() else "The command stopped: " + LoadStopped.describe(failure)
        val trace =
            when {
                "verbose" !in command.flags -> null
                failure is LoadFailedException -> failure.trace ?: LoadStopped.trace(failure)
                else -> LoadStopped.trace(failure)
            }
        terminal.line(
            if (command.asJson) {
                json(command, false, "error", error, trace)
            } else {
                "Error: $error" + trace?.let { "\n$it" }.orEmpty()
            },
        )
        return NOT_DONE
    }

    /**
     * What a load program says when it cannot start, before any command runs: the message of the root cause of an error
     * about the program's settings and registrations; of any other, such as one of the database, only its type, the
     * database's code and what to do. Where it was thrown only with `--verbose`, without any message.
     */
    public fun couldNotStart(
        failure: Throwable,
        args: Array<String>,
        terminal: LoadTerminal = LoadTerminal(),
    ): Int {
        val error = "The load program could not start: " + LoadStopped.start(failure)
        val trace = if ("--verbose" in args) LoadStopped.trace(failure) else null
        terminal.line(
            if ("--json" in args) {
                MAPPER.writeValueAsString(
                    linkedMapOf<String, Any>("ok" to false, "error" to error).apply { trace?.let { put("trace", it) } },
                )
            } else {
                "Error: $error" + (trace?.let { "\n$it" } ?: "\nWith --verbose the command also says where it happened.")
            },
        )
        return NOT_DONE
    }

    private fun json(
        command: Command,
        ok: Boolean,
        name: String,
        value: Any,
        trace: String? = null,
    ): String {
        val answer = linkedMapOf("command" to command.name, "ok" to ok, "dryRun" to command.dryRun, name to value)
        trace?.let { answer["trace"] = it }
        return MAPPER.writeValueAsString(answer)
    }

    private fun LoadTerminal.line(text: String) {
        output.append(text).append('\n')
    }

    private fun usage(problem: String): Nothing = throw Usage(problem)

    private fun parse(args: Array<String>): Command {
        val own = args.firstOrNull()?.let(OPTIONS::get) ?: usage("give one command")
        val values = HashMap<String, String>()
        val flags = HashSet<String>()
        val overwrite = LinkedHashSet<String>()
        var i = 1
        while (i < args.size) {
            val name = args[i].takeIf { it.startsWith("--") }?.substring(2).orEmpty()
            // These two take a value only for the commands that have them.
            val takesValue = if (name == "overwrite" || name == RETENTION) name in own else name in VALUED
            if (takesValue) {
                val value = args.getOrNull(++i) ?: usage("--$name needs a value")
                if (name == "overwrite") overwrite += value else values[name] = value
            } else {
                if (name !in SWITCHES && name !in own) usage("${args[0]} has no \"${args[i]}\"")
                flags += name
            }
            i++
        }
        return Command(
            args[0],
            Path.of(values["mapping"] ?: "load/mapping.json").toAbsolutePath().normalize(),
            values["tenant"],
            values["folder"]?.let(Path::of),
            "json" in flags,
            "dry-run" in flags,
            overwrite,
            flags,
            values[RETENTION]?.let {
                val days = it.toIntOrNull()?.takeIf { days -> days >= 0 } ?: usage("--$RETENTION needs a number of days")
                Duration.ofDays(days.toLong())
            },
        )
    }

    private fun execute(
        application: ApplicationContext,
        command: Command,
        terminal: LoadTerminal,
    ): Answer {
        if (!Files.exists(command.mapping)) throw LoadRefusedException("There is no mapping ${command.mapping}.")
        val given = Given(application, command, terminal)
        return when {
            command.name == "plan" || (command.name == "run" && command.dryRun) -> given.plan()
            command.name == "duplicates" -> given.duplicates()
            command.name == "run" -> given.load()
            command.name == "check" -> given.check()
            else -> given.close()
        }
    }

    // What every command is given, and the five commands.
    private class Given(
        application: ApplicationContext,
        private val command: Command,
        private val terminal: LoadTerminal,
    ) {
        private val mapping = LoadMapping.parse(Files.readString(command.mapping))
        private val folder = command.mapping.parent
        private val users = folder.resolve("users.csv")
        private val merge = folder.resolve("merge.csv")
        private val runner = application.getBean(LoadRunnerFactory::class.java).runner()
        private val tenant = tenant(application, command.tenant ?: terminal.variable(TENANT_VARIABLE))

        private fun tenant(
            application: ApplicationContext,
            given: String?,
        ): UUID {
            if (given != null) {
                return LoadValues.uuid(given) ?: throw LoadRefusedException("\"$given\" is not the id of a tenant.")
            }
            val tenancy = application.getBean(TenancyOptions::class.java)
            return tenancy.builtInTenantId.takeIf { tenancy.mode == TenancyMode.SINGLE }
                ?: throw LoadRefusedException("Name the tenant with --tenant or $TENANT_VARIABLE.")
        }

        private fun source(): LoadSource {
            command.folder?.let { return FolderLoadSource(it) }
            val url = terminal.variable(JdbcLoadSource.ENVIRONMENT_VARIABLE)
            if (url.isNullOrBlank()) {
                throw LoadRefusedException(
                    "${JdbcLoadSource.ENVIRONMENT_VARIABLE} holds no connection string, and no --folder is given.",
                )
            }
            return JdbcLoadSource.of(url)
        }

        private fun key(): LoadKey = LoadKey.fromBase64(terminal.variable(LoadKey.ENVIRONMENT_VARIABLE))

        fun plan(): Answer {
            val key = terminal.variable(LoadKey.ENVIRONMENT_VARIABLE)?.takeIf { it.isNotEmpty() }?.let(LoadKey::fromBase64)
            val plan =
                runner.plan(
                    LoadPlanRequest(mapping, source(), tenant, users, merge, key, command.historyRetention, folder),
                )
            return Answer(plan.problems.isEmpty(), plan, LoadSaid.of(plan))
        }

        fun duplicates(): Answer {
            val found = runner.duplicates(LoadDuplicatesRequest(mapping, source(), tenant, merge, command.dryRun))
            return Answer(
                true,
                found,
                "${found.groups} groups in $merge, ${found.unconfirmed} of them not confirmed. A group is merged when " +
                    "every row of it says yes under \"confirmed\" and one says yes under \"survivor\".",
            )
        }

        fun load(): Answer {
            val result =
                runner.run(
                    LoadRequest(
                        mapping,
                        source(),
                        tenant,
                        key(),
                        usersFile = users,
                        mergeFile = merge,
                        historyRetention = command.historyRetention,
                        mappingFolder = folder,
                        overwrite = command.overwrite,
                        deleteGone = "delete-gone" in command.flags,
                        reopen = "reopen" in command.flags,
                        confirm = { counts ->
                            confirmed(
                                "confirm-changes" in command.flags,
                                "The run would overwrite ${counts.overwritten} records that were changed in the application " +
                                    "and delete ${counts.deleted}${counts.cases()}.",
                            )
                        },
                    ),
                )
            return Answer(true, result, LoadSaid.of(result))
        }

        fun check(): Answer {
            val accepted = folder.resolve("accepted.json")
            val reports = folder.resolve("report")
            val report =
                runner.check(
                    LoadCheckRequest(
                        mapping,
                        source(),
                        tenant,
                        accepted = if (Files.exists(accepted)) Files.readString(accepted) else null,
                        reportFolder = reports.takeUnless { command.dryRun },
                        record = !command.dryRun,
                    ),
                )
            val noChecks = mapping.checks.isEmpty()
            val uncompared = mapping.entries.map { it.target }.distinct() - mapping.checks.map { it.entity }.toSet()
            // The whole report is in the files; the answer says the verdict and the numbers.
            val result =
                linkedMapOf(
                    "verdict" to report.verdict,
                    "holdsIf" to report.holdsIf,
                    "sums" to report.sums,
                    "rejected" to report.rejected.size,
                    "conflicts" to report.conflicts.size,
                    "noChecks" to noChecks,
                )
            val file = reports.resolve("report.html").takeUnless { command.dryRun }
            return Answer(report.verdict == "passed", result, LoadSaid.of(report, noChecks, uncompared, file))
        }

        fun close(): Answer {
            runner.close(
                LoadCloseRequest(mapping, tenant, command.dryRun) {
                    confirmed("confirm" in command.flags, "Closing sets the number series and refuses further runs.")
                },
            )
            return Answer(
                true,
                mapOf("closed" to !command.dryRun),
                if (command.dryRun) "The load can be closed." else "The load is closed.",
            )
        }

        private fun confirmed(
            given: Boolean,
            what: String,
        ): Boolean {
            if (given) return true
            val asked = if (command.asJson) terminal.questions else terminal.output
            if (!terminal.interactive) {
                asked.append(
                    "$what There is no terminal to ask at: pass the option that confirms it, and only with the consent of " +
                        "the owner of the data.\n",
                )
                return false
            }
            asked.append("$what Type yes to go on: ")
            return terminal.input()?.trim() == "yes"
        }
    }

    private const val DONE = 0
    private const val NOT_DONE = 1
    private const val WRONG_COMMAND_LINE = 2
}
