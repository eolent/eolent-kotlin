package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent attachments add <Module> <Entity>`: files on the records of an entity that exists (hub ADR 0029, spec/files.md).
 * It writes the controller of the four operations and the bean that tells the files module whose files go with a row,
 * a test, the operations and the dependency in the module's manifest, and wires the files module into the application
 * (`entity add --attachments` does the same for a new entity, through [Attachments]).
 */
internal class AttachmentsAdd(
    private val args: Args,
    private val workingDirectory: Path,
) {
    fun run(): Report {
        val words = args.positional
        val (module, entity) = words.getOrNull(MODULE_AT) to words.getOrNull(ENTITY_AT)
        if (module == null || entity == null || words.size > WORDS) {
            return failed("give the module and the entity: eolent attachments add <Module> <Entity>")
        }
        if (!module.matches(PASCAL) || !entity.matches(PASCAL)) return failed("give the module and the entity as one PascalCase word each")
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val names = ModuleNames(module, app)
        val manifest =
            Manifests.read(names.manifest)
                ?: return failed("there is no module $module: eolent module add $module first")
        if (!Manifests.hasEntity(manifest, entity)) {
            return failed("the module $module has no entity $entity: eolent entity add $entity --module $module first")
        }
        val operations = manifest["operations"]?.filter { it["entity"]?.asString() == entity }.orEmpty()
        val list =
            operations.firstOrNull { it["operationId"]?.asString().orEmpty().endsWith("List") }
                ?: return failed("module.json has no list operation of $entity: not an entity made by eolent entity add")
        val plural = list["permission"].asString().split('.')[1]
        val path = list["path"].asString().removePrefix("/api/v1/")
        if (operations.none { it["method"]?.asString() == "PATCH" && it["permission"]?.asString() == "${names.pascal}.$plural.Update" }) {
            return failed("$entity: ${Attachments.NEEDS_UPDATE}")
        }
        val plan = FilePlan(workingDirectory, args.dryRun)
        val referred = DefinitionReader.referred(names, manifest, entity)
        val next =
            Attachments.plan(plan, workingDirectory, names, manifest, entity, plural, path, referred) {
                DefinitionReader.referred(names, manifest, it)
            }
        plan.commit(COMMAND)?.let { return it }
        return Report(COMMAND, ok = true, dryRun = args.dryRun, steps = plan.steps, error = null, next = next)
    }

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    private companion object {
        const val COMMAND = "attachments add"

        /** `attachments`, `add`, the module, the entity. */
        const val WORDS = 4
        const val MODULE_AT = 2
        const val ENTITY_AT = 3
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/** What `attachments add` and `entity add --attachments` share. */
internal object Attachments {
    /** Why an entity without its update is refused: adding and removing a file take the record's Update permission (spec/files.md). */
    const val NEEDS_UPDATE =
        "files need the entity's update operation: a person who may change the record may add and remove its files, " +
            "and without it there is no such permission (leave out --no-update)"

    private val nodes = JsonNodeFactory.instance
    private val mapper = JsonMapper.builder().build()

    /**
     * Plans everything the files of [entity] need into [plan]: the controller and the test from the template, the
     * manifest's operations and dependency (changed in [manifest], which the caller writes), the build files and the
     * application's settings. Returns what to do next.
     */
    @Suppress("LongParameterList")
    fun plan(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        manifest: ObjectNode,
        entity: String,
        plural: String,
        path: String,
        referred: ReferredEntity,
        writeManifest: Boolean = true,
        referredOf: (String) -> ReferredEntity,
    ): List<String> {
        val variable = entity.replaceFirstChar { it.lowercase(Locale.ROOT) }
        val prefix = EntityNames.camel(module.kebab) + entity + "Files"
        val tests = ReferenceTests(referred, module.pkg, create = false, referredOf)
        val seeded = Isolation.seeded(module.app)
        val values =
            module.values() + tests.values() +
                mapOf(
                    "Entity" to entity,
                    "entity" to variable,
                    "entityWords" to EntityNames.words(entity).joinToString(" "),
                    "Plural" to plural,
                    "plural" to plural.replaceFirstChar { it.lowercase(Locale.ROOT) },
                    "path" to path,
                    "operationPrefix" to prefix,
                )
        plan.template("attachments", TemplateEngine(values, tests.flags() + Isolation.flags(seeded, EntityOperations())))
        addToManifest(manifest, module, entity, plural, path, prefix)
        if (writeManifest) {
            plan.change(
                root.relativize(module.manifest).toString(),
                Manifests.text(manifest),
                "the files of $entity: four operations and the dependency on the files module",
            )
        }
        wire(plan, root, module)
        markDefinition(plan, root, module, entity)
        return listOfNotNull(
            Isolation.hint(module.app, seeded),
            "a person with ${module.pascal}.$plural.Read lists and downloads the files of a $entity " +
                "(GET /api/v1/$path/{${variable}Id}/files), one with ${module.pascal}.$plural.Update adds and removes them",
            "when a $entity has a state in which it refuses an update, refuse its files in that state too: ${entity}FilesController.owner",
            "deleting a $entity through the unit of work removes its files; where rows go another way (SQL) call RecordFiles.removeAll",
            "the files are kept in a folder (eolent.files.folder; ./files under the dev profile): deploy/compose.yaml " +
                "mounts the volume files at /files for the host (EOLENT_FILES_FOLDER) and deploy/backup.sh copies the files " +
                "that have a row; with an S3 bucket instead (FILES_S3_BUCKET in deploy/.env) they are not in the backup (DEPLOYMENT.md)",
            "./gradlew build    (the generated test runs on a real database)",
        )
    }

    private fun addToManifest(
        manifest: ObjectNode,
        module: ModuleNames,
        entity: String,
        plural: String,
        path: String,
        prefix: String,
    ) {
        val item = "/api/v1/$path/{${entity.replaceFirstChar { it.lowercase(Locale.ROOT) }}Id}/files"
        val read = "${module.pascal}.$plural.Read"
        val update = "${module.pascal}.$plural.Update"
        val operations = manifest.withArray("operations")
        for (
        (suffix, method, at, permission) in
        listOf(
            listOf("List", "GET", item, read),
            listOf("Create", "POST", item, update),
            listOf("Download", "GET", "$item/{fileId}/content", read),
            listOf("Delete", "DELETE", "$item/{fileId}", update),
        )
        ) {
            if (operations.none { it["operationId"]?.asString() == "$prefix$suffix" }) {
                operations.add(
                    nodes
                        .objectNode()
                        .put("operationId", "$prefix$suffix")
                        .put("method", method)
                        .put("path", at)
                        .put("permission", permission)
                        .put("entity", entity),
                )
            }
        }
        val dependencies = manifest.withArray("dependencies")
        if (dependencies.none { it["name"]?.asString() == "files" }) {
            dependencies.add(nodes.objectNode().put("name", "files").put("versionRange", ">=" + version(module)))
        }
    }

    private fun version(module: ModuleNames): String =
        runCatching { mapper.readTree(Files.readString(module.app.root.resolve("eolent.json")))["eolentVersion"]?.asString() }.getOrNull()
            ?: CliApp.cliVersion

    // The build files and the settings: the files module in the application and in the module's API layer.
    private fun wire(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
    ) {
        insertAfter(
            plan,
            root,
            "gradle/libs.versions.toml",
            { it.startsWith("eolent-files = ") },
            { it.startsWith("eolent-kernel-web = ") },
            "eolent-files = { module = \"com.eolentislabs.eolent:eolent-files\", version.ref = \"eolent\" }",
            "eolent-files",
        )
        insertAfter(
            plan,
            root,
            "build.gradle.kts",
            { it.trim() == "implementation(libs.eolent.files)" },
            { it.trim() == "implementation(libs.eolent.kernel.web)" },
            "    implementation(libs.eolent.files)",
            "the files module in the host",
        )
        insertAfter(
            plan,
            root,
            "modules/${module.kebab}/${module.kebab}-api/build.gradle.kts",
            { it.trim() == "implementation(libs.eolent.files)" },
            { it.trim() == "implementation(libs.eolent.kernel.web)" },
            "    implementation(libs.eolent.files)",
            "the files module in the module's API layer",
        )
        // Only the development profile has a folder of its own: a deployment must say where (EOLENT_FILES_FOLDER, which Spring
        // reads as eolent.files.folder), so a host without one stops with the reason instead of keeping files in the container.
        val settings = "src/main/resources/application-dev.properties"
        val text = root.resolve(settings).takeIf(Files::isRegularFile)?.let(Files::readString)
        if (text != null && "eolent.files.folder" !in text) {
            plan.change(
                settings,
                (
                    text.trimEnd() +
                        "\n# Where the files of records are kept in development (hub spec/files.md);\n" +
                        "# a deployment sets EOLENT_FILES_FOLDER.\n" +
                        "eolent.files.folder=./files\n"
                ).toByteArray(),
                "the development folder of the files",
            )
        }
        val ignore = ".gitignore"
        val ignored = root.resolve(ignore).takeIf(Files::isRegularFile)?.let(Files::readString)
        if (ignored != null && ignored.lines().none { it.trim() == "/files/" }) {
            plan.change(
                ignore,
                (ignored.trimEnd() + "\n# The files of records in development.\n/files/\n").toByteArray(),
                "the development folder of the files",
            )
        }
    }

    // Adds [line] after the first line matching [anchor] unless one matching [present] is there; says so when there is no anchor.
    @Suppress("LongParameterList")
    private fun insertAfter(
        plan: FilePlan,
        root: Path,
        file: String,
        present: (String) -> Boolean,
        anchor: (String) -> Boolean,
        line: String,
        detail: String,
    ) {
        val text =
            plan.planned(file)?.let { String(it, Charsets.UTF_8) }
                ?: root.resolve(file).takeIf(Files::isRegularFile)?.let(Files::readString)
                ?: return
        val lines = text.lines()
        if (lines.any(present)) return
        val at = lines.indexOfFirst(anchor)
        if (at < 0) {
            plan.steps += ReportStep("edit", file, "skipped", "the files module needs this line, which could not be placed: ${line.trim()}")
            return
        }
        plan.edit(
            file,
            lines
                .toMutableList()
                .apply { add(at + 1, line) }
                .joinToString("\n")
                .toByteArray(),
            detail,
        )
    }

    // The web definition of the entity (made by entity add --ui) says attachments, so that its screens get a Files part.
    private fun markDefinition(
        plan: FilePlan,
        root: Path,
        module: ModuleNames,
        entity: String,
    ) {
        val path = EntityDefinitions.path(module, entity)
        val file = root.resolve(path).takeIf(Files::isRegularFile) ?: return
        val definition = runCatching { mapper.readTree(Files.readString(file)) as? ObjectNode }.getOrNull() ?: return
        if (definition["attachments"]?.asBoolean() == true) return
        definition.put("attachments", true)
        plan.change(path, EntityDefinitions.text(definition), "the definition of $entity for the web project: attachments")
    }
}
