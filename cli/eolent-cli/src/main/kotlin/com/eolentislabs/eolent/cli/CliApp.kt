package com.eolentislabs.eolent.cli

import com.eolentislabs.eolent.cli.db.DbAdopt
import com.eolentislabs.eolent.cli.db.DbGenerate
import com.eolentislabs.eolent.cli.db.DbImport
import com.eolentislabs.eolent.cli.hosting.DeployCommand
import com.eolentislabs.eolent.cli.hosting.DeployOptions
import com.eolentislabs.eolent.cli.hosting.HostingEnvironment
import com.eolentislabs.eolent.cli.hosting.LoginCommands
import java.io.PrintStream
import java.nio.file.Path
import java.time.Duration
import java.util.Properties

/**
 * The commands of `eolent` for the Kotlin stack. Exit codes: 0 done, 1 a step failed, 2 the command line is wrong. With
 * `--json` the only output on stdout is one [Report]; with `--dry-run` nothing is changed and the report lists what would
 * be done. Every command is idempotent: a step that is already done is `skipped`.
 */
class CliApp internal constructor(
    private val out: PrintStream,
    private val err: PrintStream,
    private val runner: ToolRunner,
    private val hosting: HostingEnvironment = HostingEnvironment(prompt = err),
    private val webEnvironment: Map<String, String> = System.getenv(),
) {
    constructor(out: PrintStream, err: PrintStream) : this(out, err, ProcessRunner)

    fun run(
        words: List<String>,
        workingDirectory: Path,
    ): Int {
        // The commands of a load are those of the application's load project: they are passed on as they are.
        if (LoadForward.takes(words)) return LoadForward(out, runner, webEnvironment).run(words, workingDirectory)
        val args = Args.parse(words)
        val report =
            when {
                args.problem != null -> {
                    usageError(args, args.problem)
                }

                // --help after any command shows the usage, as `eolent help` does, instead of running the command.
                args.help -> {
                    help(args)
                }

                args.positional.isEmpty() -> {
                    usageError(args, "no command given")
                }

                else -> {
                    command(args, workingDirectory)
                }
            }
        write(report, args.json)
        return when {
            report.exitCode != null -> report.exitCode
            report.ok -> 0
            report.command == USAGE_ERROR -> 2
            else -> 1
        }
    }

    // The commands that add something: an action, a job, a client, the files of a record, the Kafka module.
    private fun integration(
        words: String,
        args: Args,
        workingDirectory: Path,
    ): Report =
        when (words) {
            "import add" -> ImportAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            "action add" -> ActionAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            "job add" -> JobAdd(args, workingDirectory).run()
            "add kafka" -> KafkaAdd(args, workingDirectory).run()
            "client add" -> ClientAdd(args, workingDirectory).run()
            "history add" -> HistoryAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            "bulk add" -> BulkAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            else -> AttachmentsAdd(args, workingDirectory).run()
        }

    // eolent entity add, and with --lines-of the lines of a record.
    private fun entityAdd(
        args: Args,
        workingDirectory: Path,
    ): Report =
        if (args.option("lines-of") != null || args.flag("lines-of")) {
            LinesAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
        } else {
            EntityAdd(args, workingDirectory, tool = WebTool(runner, webEnvironment)).run()
        }

    // eolent db import | eolent db import --generate | eolent db adopt
    private fun database(
        words: String,
        args: Args,
        workingDirectory: Path,
    ): Report =
        when {
            words == "db adopt" -> DbAdopt(args, workingDirectory, hosting).run()
            args.flag("generate") -> DbGenerate(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            else -> DbImport(args, workingDirectory, hosting).run()
        }

    @Suppress("CyclomaticComplexMethod")
    private fun command(
        args: Args,
        workingDirectory: Path,
    ): Report {
        val words = args.positional.take(2).joinToString(" ")
        return when {
            args.positional.first() == "help" -> {
                help(args)
            }

            args.positional.first() == "version" -> {
                version(args, workingDirectory)
            }

            args.positional.first() == "new" -> {
                NewApplication(args, workingDirectory).run()
            }

            words == "db import" || words == "db adopt" -> {
                database(words, args, workingDirectory)
            }

            words == "module add" -> {
                ModuleAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            }

            words == "entity soft-delete" -> {
                SoftDeleteAdd(args, workingDirectory, WebTool(runner, webEnvironment)).run()
            }

            words == "entity add" -> {
                entityAdd(args, workingDirectory)
            }

            words in INTEGRATION_COMMANDS -> {
                integration(words, args, workingDirectory)
            }

            // Main starts the server itself (it writes no report); here only its usage problems are left.
            // (Args.parse's own problems are reported before this.)
            args.positional.first() == "mcp" -> {
                val extra = args.positional.drop(1).joinToString(" ")
                usageError(
                    args,
                    "eolent mcp takes only --root <folder> and --allow-database" + if (extra.isEmpty()) "" else ", not \"$extra\"",
                )
            }

            args.positional.first() == "login" || args.positional.first() == "logout" -> {
                login(args)
            }

            args.positional.first() == "deploy" -> {
                deploy(args, workingDirectory)
            }

            args.positional.first() == "migrations" -> {
                MigrationsCommand(args, workingDirectory, runner).run()
            }

            args.positional.first() == "load" -> {
                if (words == "load add") {
                    LoadAdd(args, workingDirectory).run()
                } else {
                    usageError(args, "give the load command: eolent load add, plan, duplicates, run, check or close")
                }
            }

            args.positional.first() == "web" -> {
                WebCommand(args, workingDirectory, WebTool(runner, webEnvironment), runner).run()
            }

            else -> {
                usageError(args, "unknown command '$words'")
            }
        }
    }

    // eolent login <Console address> | eolent login status | eolent logout [<Console address>]
    private fun login(args: Args): Report {
        val words = args.positional
        val commands = LoginCommands(hosting)
        return when {
            words[0] == "logout" && words.size <= 2 -> {
                commands.logout(words.getOrNull(1), args.dryRun)
            }

            words[0] == "login" && words == listOf("login", "status") -> {
                commands.status()
            }

            words[0] == "login" && words.size == 2 -> {
                commands.login(words[1], args.dryRun)
            }

            else -> {
                usageError(
                    args,
                    if (words[0] ==
                        "login"
                    ) {
                        "eolent login takes a Console address, or status"
                    } else {
                        "eolent logout takes at most a Console address"
                    },
                )
            }
        }
    }

    // eolent deploy [<folder>] [--server ...] [--app ...] [--set NAME=value]... [--secret NAME]... and the flags
    private fun deploy(
        args: Args,
        workingDirectory: Path,
    ): Report {
        if (args.positional.size > 2) return usageError(args, "eolent deploy takes at most one folder")
        val minutes =
            args.option("timeout")?.let {
                it.toLongOrNull()?.takeIf { value -> value >= 0 && it.all(Char::isDigit) }
                    ?: return usageError(args, "--timeout is a number of minutes")
            }
        val options =
            DeployOptions(
                folder = args.positional.getOrNull(1)?.let { workingDirectory.resolve(it).normalize() } ?: workingDirectory,
                server = args.option("server"),
                app = args.option("app"),
                settings = args.options("set"),
                secrets = args.options("secret"),
                confirmMigrations = args.flag("confirm-migrations"),
                noWait = args.flag("no-wait"),
                noCreate = args.flag("no-create"),
                includeLarge = args.flag("include-large"),
                timeout = Duration.ofMinutes(maxOf(1L, minutes ?: DeployOptions.DEFAULT_MINUTES)),
                dryRun = args.dryRun,
            )
        return DeployCommand(hosting).run(options)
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
        private val INTEGRATION_COMMANDS =
            setOf(
                "action add",
                "job add",
                "client add",
                "attachments add",
                "history add",
                "import add",
                "bulk add",
                "add kafka",
            )

        private const val USAGE_ERROR = "usage"

        /** The versions written at build time: this jar's (every Eolent artifact of the release has it), Kotlin's, Spring Boot's. */
        val buildVersions: Map<String, String> by lazy {
            val properties = Properties()
            CliApp::class.java.getResourceAsStream("/META-INF/eolent/cli/version.properties")?.use(properties::load)
            properties.stringPropertyNames().associateWith { properties.getProperty(it) }
        }

        /** The version of this jar; the same as every Eolent artifact of the release. */
        val cliVersion: String get() = buildVersions["version"] ?: "unknown"

        private val USAGE =
            """
            eolent <command> [--json] [--dry-run]

              help       This text.
              version    The version of the command line, and the launcher's pin when started by it.
              new <Name> [--here] [--database postgresql|mysql] [--tenancy single|multi] [--package <package>]
                         Creates an application: a Gradle build on this Eolent version with the platform modules, a host,
                         development settings (own key, a seeded administrator), a test on a real database,
                         the development database (compose.yaml), AGENTS.md, eolent.json and the launcher pinned to
                         this version. In a new folder <Name>, or with --here in the current folder (empty apart from
                         hidden files). Never overwrites a file: one that is already the same is skipped.
                         --tenancy single (the default) makes the application of one organisation: one built-in
                         tenant, no tenants module and no host operators; multi makes a platform for many tenants.

              module add <Name> --entity <Entity> [--plural <Plural>] [--field <field>]... [--sortable <field>]... [--filterable <field>]... [--ui] [--import|--no-import] [operations]
                         In an application: a module in modules/<name>/ (the five layers of hub ADR 0004), its manifest,
                         wired into settings.gradle.kts and the host's build, and its first entity as entity add writes it.
              entity add <Entity> --module <Module> [--plural <Plural>] [--field <field>]... [--sortable <field>]... [--filterable <field>]... [--number <Field>] [--ui] [--owned person|department] [--history] [--bulk] [--import|--no-import] [operations]
              entity add <Line> --module <Module> --lines-of <Record> [--total name=a*b] [--plural <Plural>] [--field <field>]... [--ui]
                         An entity in a module: list, create, get and change over the API, its permissions and operations
                         in the manifest, the migration for both databases' folders, and a test.
                         A field is name:type[:required|:server|:sortable|:filterable|:<length>|:precision=P,S|:ref=Entity|:values=A|B:default=A|
                         :group=Title], type one of string, text (long text: 20000 characters, or a length up to 40000, a
                         textarea, not in the items of a list, never the name of a row), int, long, decimal, bool, date, datetime, guid, json (an object of any shape, at most 20000 characters or the
                         length given, up to 40000: not in the items of a list), secret (a value that is
                         written and never read back; its name ends in Password, Secret, Token, ApiKey or PrivateKey,
                         required is its only option and --ui is refused) (default:
                         name:string:required:200). group=Title puts a field into a section of that title on the form and
                         the record page. A row is named by the first required string field a client
                         writes, else by the first optional one (a field of values only when there is no other), else
                         by the --key when it is a number, else by a short id (the last 8 hex digits of its id); ref= names an entity of the same module (a list filter, required
                         only with :required, no foreign key), or an add-on's record, ref=Parties.Company or
                         ref=Invoicing.Product: a plain guid, unchecked, which the screens show by name; values= are the PascalCase
                         codes a string field takes (checked by the server, labels in the module's i18n/en.json and
                         cs.json) and default= the one a create without the field starts at. Every entity's definition goes to modules/<module>/entities/<Entity>.json; with --ui
                         its screens (list, create form, detail, texts, tests) go into the web project too.
                         --number <Field> (entity add only) numbers every new record from a gap-free series of its tenant: a
                         read-only text field that no request holds, six digits (more after 999999), which names the record.
                         --lookup makes a list a tenant manages (a priority, a category): its fields are name, code
                         and sortOrder (no --field), its list sorts by sortOrder, a reference to it is a select of all
                         its rows, and --row Code[=Name] (repeatable, in order) are the starting rows every new tenant
                         gets. A status the code relies on is a field of values instead.
                         --lines-of makes the entity the lines of an entity of the same module (hub spec/lines.md): saved,
                         read and deleted only with their record, with a preview and a list of their own. --total
                         total=quantity*unitPrice adds an amount to each line and its sum to the record. With --ui the
                         record's screens are written with its lines when it has no page yet; else the report says which
                         files to delete first.
                         Operations: --delete adds DELETE (If-Match) with the <Module>.<Plural>.Delete permission, or the
                         one --delete-permission <Word> names (Moderate: <Module>.<Plural>.Moderate). The delete keeps the
                         row, hidden: it can be restored (POST .../actions/restore, Restore permission) or removed for good
                         (.../actions/purge, Purge permission) and the list of deleted rows is filter[deleted]=true; after the
                         retention period (setting Jobs.SoftDelete.RetentionDays, 30 days) the daily job purges it. --hard-delete
                         keeps the old delete that removes the row at once. It does not look for
                         rows of other entities that still refer to the deleted one (no foreign keys: check that
                         yourself). --no-create and --no-update leave out POST or PATCH, their permission and manifest
                         row, for rows made or changed by something else; the use cases keep create and update for the
                         application's own code. For the screens of an entity made before the web project, run the
                         same entity add again with --ui: a file that is already the same is skipped, and a file changed by
                         hand stops the command before it writes anything.
                         A list is read newest first; it sorts by createdAt and by the field that names a row, and filters
                         by id, each reference and each field of values. sortable (or --sortable <field>) adds a sort by a
                         field that is no bool, guid, secret or long text (records without a value come last, both
                         ways), and filterable (or --filterable <field>) a filter: a date, time or number takes gte, gt, lte and lt too. Each gets an index,
                         so a text of more than 500 characters is neither.
                         q finds a part of the name of a row and composes with both; no index serves it, so it reads the
                         tenant's rows.
                         server (or --server <field>, repeatable) marks a field only the module writes (a status, a
                         supplier's reference, the last error): in the answer, in no request, sample body or form; a new
                         row starts at its default. --key <field> is the natural key the other side names a row by (a
                         required string, int, long or guid without values, not server), --key-within <field> the parent
                         id it is unique within: a unique index on (tenant, [parent,] key) and the store's findByKey and
                         remove. With --no-create --no-update the entity is a mirror that a sync writes through its store.
                         --owned person|department shows each person only the rows that are theirs (hub spec/record-access.md):
                         person, the rows they created; department, the rows of the departments they belong to (the
                         client names the department, `departmentId`). Two permissions are added, <Module>.<Plural>.ReadAll
                         and .WriteAll, that lift the rule (the tenant administrator holds both); a row that is not visible is
                         a 404. Not for a lookup; --owned department needs the native create (the client names the department).

              bulk add <Module> <Entity>
                         Several records of an existing entity deleted, changed and restored in one request (hub
                         spec/many-rows.md): POST /api/v1/<plural>/actions/delete-many, change-many and restore-many, all
                         records or none. Each takes <Module>.<Plural>.DeleteMany or .ChangeMany and the permission for one
                         record. Writes a controller and its test, the permissions and "bulk": true in the manifest and in the
                         definition for the web project. entity add --bulk does the same for a new entity.
              history add <Module> <Entity>
                         A history on every record of an entity that exists (hub spec/history.md): GET
                         /api/v1/<plural>/{id}/history says who changed the record and when, newest first, with the old and new
                         values, from the audit log. It takes <Module>.<Plural>.ReadHistory and .Read. Writes the operation and
                         its test, the permission and "history": true in the manifest and in the definition for the web
                         project. entity add --history does the same for a new entity.

              import add <Module> --entity <Entity>
                         The import of an entity that exists, also one changed by hand (hub spec/import.md):
                         POST /api/v1/<plural>/actions/import takes rows with the properties of the create request, checks
                         them (dryRun) or creates all of them or none; it takes <Module>.<Plural>.Import and Create. A row
                         may name a linked record of the module by its key or name, and a row whose key a record has is
                         skipped. Needs the create; what is not found in the code is named and nothing is written.
                         entity add and module add give a new entity the same: with --ui and a create it is on,
                         --no-import leaves it out, --import asks for it also without --ui.

              entity soft-delete <Module> <Entity>
                         Turns the delete an entity has into the soft delete (the default of entity add --delete): a delete
                         keeps the row, hidden; Restore and Purge bring it back or remove it for good. Changes the row, store,
                         use cases, controller, bean, permissions, manifest and tests, and writes a migration for both
                         databases. It never adds a delete (an entity without one is refused), checks every line it changes
                         before it writes anything, and a repeat changes nothing. In an application with a web project
                         the entity's screens are changed too (eolent-web soft-delete): the question, Undo, the Deleted view.

              action add <Module> <Entity> <verb> [--collection [--ui]] [--request <field>,...] [--response entity|<Record>]
                         An action on one row: POST /api/v1/<plural>/{id}/actions/<verb> (verb one word or words joined
                         by hyphens; its PascalCase form is not Read, Create, Update or Delete), the permission
                         <Module>.<Plural>.<Verb> after the entity's own, the manifest operation, the use case
                         <Entity><Verb>Action to fill in, and a test with and without the permission. --request fields
                         are as for entity add without secret, ref=, values=, default=, group= and server; the answer is the entity
                         (with its ETag) or a record of its own (--response RefreshResult).

              add kafka
                         Adds the optional Kafka module (spec/kafka.md) to the host, with the jobs module it needs: its
                         dependency, a development broker in compose.yaml and eolent.kafka.* in the dev profile (the events
                         of the application's modules go to the topic "events"). Reading a topic is configured by hand.
              job add <Name> --module <Module> [--tenancy perTenant|host|boundTenant] [--cron "<5 fields>"]
                         [--time-zone <IANA>] [--calendar <calendar>] [--no-run-permission] [--queue]
                         A background job (spec/jobs.md, docs/integrations.md): its class in the application layer, its
                         registration, its manifest entry (the module prefix is added to the name) with the run
                         permission <Module>.Jobs.Run (<Module>.HostJobs.Run for a host job), and a test. Without --cron
                         it runs only when started. The job's work must be safe to run again for the same occurrence: it
                         is a loop over items that goes on past a failed item and fails the run at the end. Started by
                         POST /api/v1/jobs/{name}/actions/run (Idempotency-Key), its run read at GET /api/v1/job-runs/{id}.
                         With --queue it is a queued job (spec/jobs.md section 9): code adds entries with JobEntries and each
                         entry is one run. It takes no schedule, its tenancy is perTenant or boundTenant, and it has the run
                         permission, which runs a failed entry again.
              client add <Service> --module <Module> [--base-address <https address>] [--auth none|key|bearer|basic] [--header <name>]
                         A client of an outside service (docs/integrations.md): its interface, its implementation on
                         EolentHttpClients (timeouts, safe retries, a circuit breaker), the setting <Module>.<Service>.
                         BaseAddress and with --auth its credential, which the kernel sends to the base address only:
                         key (secret <Module>.<Service>.ApiKey in --header, X-Api-Key), bearer (the same key as
                         Authorization: Bearer) or basic (<Module>.<Service>.User and secret .Password), and a test.

              load add [--source <name>] [--describe <names.json>]
                  Makes the load project of the application (loader/) and load/mapping.json with its checks from
                  import/*.import.json (eolent db import), or from the description file alone, lists every gap in
                  load/gaps.md and makes the load key (load/load-key.env, never committed). It overwrites no file.
              load plan|duplicates|run|check|close [--mapping <file>] [--tenant <id>] [--folder <folder>]
                  run: [--overwrite <Module.Entity>]... [--delete-gone] [--confirm-changes] [--reopen]; close: [--confirm]
                  Builds and runs the load project (docs/load.md). DB_URL, DB_USER, DB_PASSWORD, EOLENT_LOAD_SOURCE
                  and, for run, EOLENT_LOAD_KEY come from the environment. What needs a yes needs its option.
              migrations add <Name>
                         An empty migration for a change written by hand, with the next free version, in both databases'
                         folders (src/main/resources/db/migration/postgresql and mysql). entity add writes its table itself.
              migrations apply
                         Applies the migrations to the development database (or DB_URL, DB_USER, DB_PASSWORD) through the
                         application's ./gradlew eolentMigrate, and stops before the host serves anything.

              db import --module <Name> [--provider postgresql|mysql] [--schema <schema>] [--connection <ENV_VARIABLE>]
                        [--tables a,b,c] [--describe <names.json>] [--driver <jar>] [--for-load]
                         Reads one schema of an existing database (on MySQL a schema is a database) and writes
                         import/<Module>.import.json, the report a person answers, and import/<Module>.import.md, and says what
                         changed since the last time (import/<Module>.changes.md). It never changes the database. The connection string is a JDBC URL in the
                         environment variable EOLENT_DB_CONNECTION (or the one --connection names), never an argument.
                         MySQL needs the driver of a built application (found below the current folder, or --driver).
                         --for-load reads for a load into an application of its own (eolent load add): nothing about adopting
                         the tables is asked or written in the .md file.

              db import --module <Name> --generate
                         Writes a module over the tables from the answered report (connects to nothing): read-only,
                         but create and change where the report switches writing on. It writes nothing while a
                         question is open. A second run writes what is new or changed (import/<Module>.generated.json says
                         what was written): a file a person changed is never overwritten, it is named, with the difference
                         in import/<Module>.patch.

              db adopt --module <Name> [--rollback] [--apply [--database <name>]] [--connection <ENV_VARIABLE>] [--driver <jar>]
                         Shows the adoption script of the module (or the rollback) with the server and the database it would
                         run on; --apply runs it, after the name of the database is typed (--database <name> where there is
                         no terminal). It refuses a database that changed since the import, and records what it ran in
                         import/<Module>.applied.json.

              web add [--auth oidc|own|proxy]
                         The application's web project in web/ (Vite, React, the @eolent/* kit), its development server
                         pointed at the host on port 8081. --auth proxy: behind your proxy, which signs people in and adds
                         the token (the host verifies the proxy's tokens, eolent.jwt.issuer-uri). Runs @eolent/web
                         through npx: needs Node.js 22.18 or newer.
              web sync   Writes the host's API description (./gradlew eolentOpenApi, no database) and regenerates the web
                         project's typed client from it. Run it after every change of the API.

              deploy [<folder>] [--server <Console address>] [--app <short name>] [--set NAME=value]... [--secret NAME]...
                     [--confirm-migrations] [--no-wait] [--no-create] [--include-large] [--timeout <minutes>]
                         Packs the application's folder (without .git, build output, installed packages, .env files, keys,
                         databases, logs and files over 20 MB, and says what it left out), finds or creates the application
                         at the Console you are signed in at, sets the values you give, uploads the source, starts the
                         deployment and follows it until the application is online or has failed (the failing step and the
                         end of its log are in the report). The short name comes from --app, else eolent.json
                         (hosting.application, written after the first success), else the folder's name when that is a
                         valid short name. A secret's value is read from the environment variable of its name, or asked
                         for, never taken from an argument. Exit codes: 0 online, 1 failed, 2 wrong command line,
                         3 not signed in or refused. With EOLENT_TOKEN and EOLENT_SERVER set no sign-in is needed.
              login <Console address> | login status | logout [<Console address>]
                         Signs in at a Console with the identity provider's device flow (an address and a code to enter in
                         a browser, on any computer) and keeps the sign-in in ~/.eolent/credentials.json, which only you
                         can read (the .NET command line reads the same file); it is renewed without asking. `login status`
                         says where you are signed in, `logout` forgets a sign-in. A build server sets EOLENT_TOKEN instead.

              mcp [--root <folder>] [--allow-database]
                         The development-time MCP server over stdin and stdout: tools to list the modules, manifests and
                         operations, search and read the documents, and run the commands above. --allow-database adds the
                         tool that applies migrations. An application's .mcp.json starts it: java eolent/Eolent.java mcp.

            Every command but mcp takes --json (one JSON report on stdout) and --dry-run (change nothing, list the steps). Exit codes: 0 done, 1 a step failed, 2 the command line is wrong.

            """.trimIndent()
    }
}

/** The command line split into words: positional words, flags, options with a value, and the first problem found. */
internal data class Args(
    val positional: List<String>,
    val flags: Set<String>,
    val options: Map<String, List<String>>,
    val problem: String?,
) {
    val json: Boolean get() = "--json" in flags
    val dryRun: Boolean get() = "--dry-run" in flags
    val help: Boolean get() = "--help" in flags

    fun flag(name: String): Boolean = "--$name" in flags

    fun option(name: String): String? = options["--$name"]?.lastOrNull()

    /** Every value of an option that may be given more than once (`--field`). */
    fun options(name: String): List<String> = options["--$name"].orEmpty()

    companion object {
        private val knownFlags =
            setOf(
                "--json",
                "--dry-run",
                "--help",
                "--here",
                "--ui",
                "--delete",
                "--hard-delete",
                "--no-create",
                "--no-update",
                "--allow-database",
                "--lookup",
                "--no-run-permission",
                "--queue",
                "--attachments",
                "--history",
                "--bulk",
                "--confirm-migrations",
                "--no-wait",
                "--include-large",
                "--for-load",
                "--collection",
                "--import",
                "--no-import",
                "--generate",
                "--apply",
                "--rollback",
            )
        private val knownOptions =
            setOf(
                "--database",
                "--package",
                "--entity",
                "--plural",
                "--number",
                "--module",
                "--field",
                "--auth",
                "--delete-permission",
                "--root",
                "--row",
                "--tenancy",
                "--cron",
                "--time-zone",
                "--calendar",
                "--base-address",
                "--header",
                "--key",
                "--key-within",
                "--server",
                "--sortable",
                "--filterable",
                "--request",
                "--response",
                "--owned",
                "--connection",
                "--provider",
                "--schema",
                "--tables",
                "--describe",
                "--driver",
                "--app",
                "--set",
                "--secret",
                "--lines-of",
                "--total",
                "--timeout",
                "--source",
            )

        fun parse(words: List<String>): Args {
            val positional = mutableListOf<String>()
            val flags = mutableSetOf<String>()
            val options = mutableMapOf<String, MutableList<String>>()
            var problem: String? = null
            var index = 0
            while (index < words.size) {
                val word = words[index]
                when {
                    word in knownFlags -> {
                        flags += word
                    }

                    // A value never starts with --: `--database --json` is a missing value, and --json still counts.
                    word in knownOptions && index + 1 < words.size && !words[index + 1].startsWith("--") -> {
                        options.getOrPut(word) { mutableListOf() } +=
                            words[++index]
                    }

                    word in knownOptions -> {
                        problem = problem ?: "the option $word needs a value"
                    }

                    word.startsWith("--") -> {
                        problem = problem ?: "unknown option $word"
                    }

                    else -> {
                        positional += word
                    }
                }
                index++
            }
            return Args(positional, flags, options, problem)
        }
    }
}
