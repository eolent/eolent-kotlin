package com.eolentislabs.eolent.cli

import java.nio.file.Files

/**
 * `--ui` of `eolent action add --collection`: the button for the action on the entity's list screen, added by
 * `eolent-web collection-action` after the backend's files (decision 3 of the collection-actions plan).
 */
internal class ActionButton(
    private val args: Args,
    private val tool: WebTool?,
) {
    /** What --ui needs, checked before anything is written; null when it is not asked for or can work. */
    fun problem(
        app: Application,
        module: ModuleNames,
        entity: String,
        collection: Boolean,
        request: List<EntityField>,
    ): String? {
        if (!args.flag("ui")) return null
        val web = app.root.resolve(WebCommand.WEB)
        val page = "${WebCommand.WEB}/src/modules/${module.kebab}/${EntityNames.words(entity).joinToString("-")}.tsx"
        val required = request.firstOrNull { it.required }
        val problem =
            when {
                !collection -> {
                    "--ui is for an action on the whole collection (--collection): the screens have a button for it in the list's actions"
                }

                required != null -> {
                    "--ui sends an empty request and ${required.name} is required: " +
                        "leave out --ui and write the button by hand, or make the property optional"
                }

                !Files.isRegularFile(web.resolve("package.json")) -> {
                    "--ui needs the web project, and there is none in ${WebCommand.WEB}/: eolent web add first"
                }

                !Files.isRegularFile(app.root.resolve(page)) -> {
                    "$entity has no screens in the web project ($page): eolent entity add $entity --ui first"
                }

                else -> {
                    tool!!.collectionActionProblem()
                }
            }
        return problem ?: if (args.dryRun) null else tool!!.nodeProblem(app.root)
    }

    /** Runs the command after the backend's files; the steps it reports and its error. */
    fun run(
        module: ModuleNames,
        entity: String,
        verb: String,
        route: String,
        request: List<EntityField>,
    ): Pair<List<ReportStep>, String?> {
        if (args.dryRun) {
            return listOf(ReportStep("run", "eolent-web collection-action (${tool!!.packageSpec})", "planned", "the button for $verb")) to
                null
        }
        val arguments =
            listOf(
                "--definition",
                EntityDefinitions.path(module, entity),
                "--verb",
                verb,
                "--route",
                route,
                "--body",
                if (request.isEmpty()) "none" else "empty",
                "--web",
                WebCommand.WEB,
            )
        return tool!!.run("collection-action", arguments, module.app.root)
    }

    /** The report: the files' steps, then the button's steps and error when --ui ran. */
    fun report(
        files: List<ReportStep>,
        next: List<String>,
        screens: Pair<List<ReportStep>, String?>?,
    ): Report {
        val ui = if (screens != null) listOf("eolent web sync", "cd ${WebCommand.WEB} && npm run typecheck && npm test") else emptyList()
        val steps = files + screens?.first.orEmpty()
        return Report(
            "action add",
            ok = screens?.second == null,
            dryRun = args.dryRun,
            steps = steps,
            error = screens?.second,
            next =
                next + ui + tool?.next.orEmpty(),
        )
    }
}
