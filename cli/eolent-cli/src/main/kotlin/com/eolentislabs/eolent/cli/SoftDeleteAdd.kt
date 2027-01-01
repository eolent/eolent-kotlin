@file:Suppress("ktlint:standard:max-line-length", "MaxLineLength", "StringShouldBeRawString")

package com.eolentislabs.eolent.cli

import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale

/**
 * `eolent entity soft-delete <Module> <Entity>`: turns the delete an entity has into the soft delete of hub ADR 0039
 * (`spec/soft-delete.md`), the one `entity add --delete` writes today: a delete keeps the row, hidden, and it can be restored
 * or purged. It never adds a delete (an entity without one is refused), changes the row class, the store, the use cases, the
 * controller, the bean, the permissions, the manifest and the tests, and names the migration it writes. Every anchor is
 * checked before a file is written: a change made by hand that it cannot find stops it with the line to change; a repeat
 * changes nothing.
 */
internal class SoftDeleteAdd(
    private val args: Args,
    private val workingDirectory: Path,
    private val tool: WebTool,
) {
    @Suppress("CyclomaticComplexMethod", "LongMethod", "ReturnCount")
    fun run(): Report {
        val words = args.positional
        val (module, entity) = words.getOrNull(MODULE_AT) to words.getOrNull(ENTITY_AT)
        if (module == null || entity == null || words.size > WORDS) {
            return failed("give the module and the entity: eolent entity soft-delete <Module> <Entity>")
        }
        if (!module.matches(PASCAL) || !entity.matches(PASCAL)) return failed("give the module and the entity as one PascalCase word each")
        val app = Application.at(workingDirectory) ?: return failed(Application.NOT_AN_APPLICATION)
        val names = ModuleNames(module, app)
        val manifest =
            Manifests.read(names.manifest) ?: return failed("there is no module $module: eolent module add $module first")
        val declared =
            manifest["entities"]?.firstOrNull { it["name"]?.asString() == entity }
                ?: return failed("the module $module has no entity $entity: eolent entity add $entity --module $module first")
        val again = declared["softDelete"]?.asBoolean() == true
        // Soft from the start (no migration of this command): nothing to convert, and a migration would add columns the
        // table has. An entity that this command converted goes on: a repeat is how its screens are changed later.
        if (again && Migrations.all(app.root).none { it.second == migrationName(names, entity) }) return alreadySoft(names, entity)
        if (manifest["entities"].values().any { it["linesOf"]?.asString() == "$module.$entity" }) {
            return failed(
                "$entity has lines, and this command does not convert a record with lines: add the soft delete to it by hand (the " +
                    "class, the row, the manifest and the controller as eolent entity add --delete writes them; its restore answers " +
                    "the record with its lines, ${entity}Lines.of)",
            )
        }
        val operations = manifest["operations"]?.filter { it["entity"]?.asString() == entity }.orEmpty()
        val list =
            operations.firstOrNull { it["operationId"]?.asString().orEmpty().endsWith("List") }
                ?: return failed("module.json has no list operation of $entity: not an entity made by eolent entity add")
        val delete =
            operations.firstOrNull {
                it["method"]?.asString() == "DELETE" &&
                    it["path"]?.asString().orEmpty().count { c -> c == '/' } == ITEM_DEPTH
            }
                ?: return failed("$entity has no delete: it is not given one by this command (eolent entity add $entity --delete)")
        val plural = list["permission"].asString().split('.')[1]
        val path = list["path"].asString().removePrefix("/api/v1/")
        val plan = FilePlan(workingDirectory, args.dryRun)
        val problems = mutableListOf<String>()
        val deletePermission = delete["permission"].asString().substringAfterLast('.')
        val code = Code(names, entity, plural, path, deletePermission, ApiRoute.of(manifest, entity, plural).variable)
        code.edits(app.root).forEach { edit ->
            val file = app.root.resolve(edit.file)
            val text = file.takeIf(Files::isRegularFile)?.let(Files::readString)
            if (text == null) {
                if (!edit.optional) problems += "${edit.file} is missing: it is written by entity add $entity"
                return@forEach
            }
            when (val result = edit.apply(text)) {
                is Applied.Changed -> plan.change(edit.file, result.text.toByteArray(), edit.detail)
                is Applied.Already -> plan.steps += ReportStep("edit", edit.file, "skipped", "already soft")
                is Applied.Stuck -> problems += "${edit.file}: ${result.reason}"
            }
        }
        if (problems.isNotEmpty()) {
            problems.forEach { plan.fail("", it) }
            return Report(
                COMMAND,
                ok = false,
                dryRun = args.dryRun,
                steps = plan.steps,
                error = "${problems.first()}; nothing was written",
            )
        }
        manifest(plan, names, manifest, declared as ObjectNode, entity, plural, path, delete)
        val screens = Screens(app, names, entity)
        screens.problem()?.let { return failed(it) }
        screens.definition(plan)
        val migration = migration(plan, app, names, entity)
        plan.commit(COMMAND)?.let { return it }
        val (ran, screensError) = screens.convert()
        val next =
            if (again && plan.steps.all { it.status == "skipped" }) {
                emptyList()
            } else {
                listOf(
                    "from now on a delete keeps the row: it is hidden and can be restored or purged",
                    "the migration ${migration.first} (both databases) adds the columns of the deleted rows: eolent migrations apply, " +
                        "then ./gradlew build (the generated test proves delete, the deleted list, restore and purge)",
                    "grant ${names.pascal}.$plural.Restore and ${names.pascal}.$plural.Purge to the roles that may bring deleted " +
                        "records back or remove them for good; one who holds neither cannot list the deleted rows",
                    "rows deleted before this change were removed for good, there is nothing to restore; a unique key now also counts " +
                        "the deleted rows (a deleted record keeps its value until it is purged)",
                    screens.next(),
                ) +
                    listOfNotNull(
                        (
                            "${entity}BulkController.kt was written for the delete for good: delete it and run eolent bulk add $module " +
                                "$entity again, so that delete-many answers the new versions and restore-many is there"
                        ).takeIf { declared["bulk"]?.asBoolean() == true },
                    )
            }
        // The code is written by now, also when the screens could not be changed: the migration is said all the same.
        val steps = plan.steps + ran
        return Report(
            COMMAND,
            ok = screensError == null,
            dryRun = args.dryRun,
            steps = steps,
            error = screensError,
            next = next + tool.next,
        )
    }

    // The web screens of the entity, if the application has a web project: they say what a delete does, so they change
    // with it.
    private inner class Screens(
        private val app: Application,
        names: ModuleNames,
        private val entity: String,
    ) {
        private val path = EntityDefinitions.path(names, entity)
        private val file = app.root.resolve(path)
        private val web = Files.isRegularFile(app.root.resolve(WebCommand.WEB).resolve("package.json"))
        private val defined = Files.isRegularFile(file)
        private val converting = web && defined && tool.canConvertScreens()

        fun problem(): String? = if (converting && !args.dryRun) tool.nodeProblem(app.root) else null

        fun definition(plan: FilePlan) {
            if (!defined) return
            val definition = runCatching { JsonMapper.builder().build().readTree(Files.readString(file)) }.getOrNull()
            // Version 1 knows no softDelete.
            if (definition !is ObjectNode || definition["definitionVersion"]?.asInt() != EntityDefinitions.VERSION) return
            if (definition["softDelete"]?.asBoolean() == true) return
            definition.put("softDelete", true)
            plan.change(path, EntityDefinitions.text(definition), "softDelete in the web definition of $entity")
        }

        fun convert(): Pair<List<ReportStep>, String?> {
            if (!converting) return emptyList<ReportStep>() to null
            if (args.dryRun) {
                val planned = ReportStep("run", "eolent-web soft-delete (${tool.packageSpec})", "planned", "the screens of $entity")
                return listOf(planned) to null
            }
            return tool.run("soft-delete", listOf("--definition", path, "--web", WebCommand.WEB), app.root)
        }

        fun next(): String =
            when {
                converting -> {
                    "eolent web sync, then cd ${WebCommand.WEB} && npm run typecheck && npm test"
                }

                !web -> {
                    "the application has no web project: there are no screens to change"
                }

                !defined -> {
                    "$entity has no definition for the web project ($path), so no screen was changed: check that none says " +
                        "that a removed record is gone for good"
                }

                else -> {
                    "the screens of $entity still say that a removed record is gone for good: this release's @eolent/web " +
                        "cannot change them; use the eolent of a later release, or set EOLENT_WEB_PACKAGE, and run this command again"
                }
            }
    }

    private fun tableName(
        names: ModuleNames,
        entity: String,
    ): String = (EntityNames.words(names.pascal) + EntityNames.words(entity)).joinToString("_")

    private fun migrationName(
        names: ModuleNames,
        entity: String,
    ): String = "soft_delete_" + tableName(names, entity)

    private fun alreadySoft(
        names: ModuleNames,
        entity: String,
    ) = Report(
        COMMAND,
        ok = true,
        dryRun = args.dryRun,
        steps =
            listOf(
                ReportStep(
                    "edit",
                    workingDirectory.relativize(names.manifest).toString(),
                    "skipped",
                    "$entity is soft already: a delete keeps the row, and nothing was written",
                ),
            ),
        error = null,
    )

    private fun failed(problem: String) = Report(COMMAND, ok = false, dryRun = args.dryRun, steps = emptyList(), error = problem)

    // The manifest: softDelete on the entity, the two permissions after the delete's, the two operations after the delete's.
    @Suppress("LongParameterList")
    private fun manifest(
        plan: FilePlan,
        names: ModuleNames,
        manifest: ObjectNode,
        declared: ObjectNode,
        entity: String,
        plural: String,
        path: String,
        delete: tools.jackson.databind.JsonNode,
    ) {
        val nodes = JsonNodeFactory.instance
        declared.put("softDelete", true)
        val group = "${names.pascal}.$plural"
        val permissions = manifest.withArray("permissions")
        val deleteName = delete["permission"].asString()
        val at = permissions.indexOfFirst { it["name"]?.asString() == deleteName }
        var position = if (at >= 0) at + 1 else permissions.size()
        for (action in listOf(EntityOperations.RESTORE, EntityOperations.PURGE)) {
            if (permissions.none { it["name"]?.asString() == "$group.$action" }) {
                permissions.insert(position++, nodes.objectNode().put("name", "$group.$action").put("parent", group))
            }
        }
        val prefix = EntityNames.camel(names.kebab) + plural
        val item = ApiRoute.of(manifest, entity, plural).item
        val operations = manifest.withArray("operations")
        var spot = operations.indexOfFirst { it["operationId"]?.asString() == delete["operationId"].asString() } + 1
        for ((suffix, action) in listOf("Restore" to EntityOperations.RESTORE, "Purge" to EntityOperations.PURGE)) {
            if (operations.none { it["operationId"]?.asString() == "$prefix$suffix" }) {
                operations.insert(
                    spot++,
                    nodes
                        .objectNode()
                        .put("operationId", "$prefix$suffix")
                        .put("method", "POST")
                        .put("path", "$item/actions/${suffix.lowercase(Locale.ROOT)}")
                        .put("permission", "$group.$action")
                        .put("entity", entity),
                )
            }
        }
        plan.change(
            workingDirectory.relativize(names.manifest).toString(),
            Manifests.text(manifest),
            "softDelete on $entity, its Restore and Purge permissions and operations",
        )
    }

    // The columns of the deleted rows, in a migration of its own in both databases' folders (named, never numbered by the user).
    private fun migration(
        plan: FilePlan,
        app: Application,
        names: ModuleNames,
        entity: String,
    ): Pair<String, String> {
        val table = tableName(names, entity)
        val name = migrationName(names, entity)
        val version = Migrations.version(app.root, name)
        for (vendor in Migrations.VENDORS) {
            val sql =
                if (vendor == "postgresql") {
                    "alter table $table add column is_deleted boolean not null default false;\n" +
                        "alter table $table add column deleted_at timestamp(6) with time zone;\n" +
                        "alter table $table add column deleted_by uuid;\n" +
                        "create index ix_${table}_deleted on $table (tenant_id, is_deleted, deleted_at);\n"
                } else {
                    "alter table $table add column is_deleted bit(1) not null default b'0',\n" +
                        "    add column deleted_at datetime(6) null,\n" +
                        "    add column deleted_by binary(16) null,\n" +
                        "    add index ix_${table}_deleted (tenant_id, is_deleted, deleted_at);\n"
                }
            plan.add(
                "${Migrations.folder(vendor)}/${Migrations.fileName(version, name)}",
                (
                    "-- A delete of $entity keeps the row (hub spec/soft-delete.md): who deleted it and when, and the index the deleted list\n" +
                        "-- and the daily purge read. A unique index of the table counts a deleted row too.\n$sql"
                ).toByteArray(),
            )
        }
        return Migrations.fileName(version, name) to name
    }

    private companion object {
        const val COMMAND = "entity soft-delete"
        const val WORDS = 4
        const val MODULE_AT = 2
        const val ENTITY_AT = 3
        const val ITEM_DEPTH = 4
        val PASCAL = Regex("^[A-Z][A-Za-z0-9]*$")
    }
}

/** What one edit of a file came to. */
internal sealed interface Applied {
    class Changed(
        val text: String,
    ) : Applied

    data object Already : Applied

    class Stuck(
        val reason: String,
    ) : Applied
}

/** The changes of one file: each is an anchor and what replaces it; all are found before the file is written. */
internal class FileEdit(
    val file: String,
    val detail: String,
    /** A file the entity may not have (the generated test of an entity made before it). */
    val optional: Boolean = false,
    /** Present in a file that is soft already. */
    private val marker: String,
    private val steps: List<Step>,
) {
    class Step(
        val anchor: String,
        val replacement: String,
        /** The anchor is a regular expression whose first group is kept as `$1` in the replacement. */
        val regex: Boolean = false,
        /** Left alone when this text is there already (an import another feature added). */
        val unless: String? = null,
        val what: String,
    )

    fun apply(text: String): Applied {
        // A file with Windows line ends is matched as if it had plain ones, and keeps its own.
        if ("\r\n" in text) {
            return when (val done = apply(text.replace("\r\n", "\n"))) {
                is Applied.Changed -> Applied.Changed(done.text.replace("\n", "\r\n"))
                else -> done
            }
        }
        if (marker in text) return Applied.Already
        var current = text
        for (step in steps) {
            if (step.unless != null && step.unless in current) continue
            current =
                if (step.regex) {
                    val found = Regex(step.anchor).find(current) ?: return Applied.Stuck(stuck(step))
                    current.replaceRange(found.range, step.replacement.replace("\$1", found.groupValues.getOrElse(1) { "" }))
                } else {
                    val at = current.indexOf(step.anchor)
                    if (at < 0) return Applied.Stuck(stuck(step))
                    current.substring(0, at) + step.replacement + current.substring(at + step.anchor.length)
                }
        }
        return Applied.Changed(current)
    }

    private fun stuck(step: Step): String =
        "${step.what}: this line was not found (changed by hand?), so it was not converted: ${step.anchor.trim().lines().first()}"
}

/** What the answer class of an entity with secrets gets with the soft delete: the same from `entity add` and `entity soft-delete`. */
internal object SoftAnswer {
    const val PROPERTIES =
        "    /** When and by whom a deleted record was deleted: set only in the list of deleted records (`filter[deleted]=true`). */\n" +
            "    val deletedAt: Instant? = null,\n    val deletedBy: UUID? = null,\n"
    const val ARGUMENTS = ", deletedAt, deletedBy"
}

// The tie of the store in [store]: the newest one when it has it, else [old].
private fun tieOf(
    store: Path,
    old: String,
): String {
    val newest = "\"r.id ${'$'}{if (query.sort.first().descending) \"desc\" else \"asc\"}\""
    return if (Files.isRegularFile(store) && newest in Files.readString(store)) newest else old
}

/** The text of the soft entity, as the templates of `entity add` write it. */
internal class Code(
    private val module: ModuleNames,
    private val entity: String,
    private val plural: String,
    private val path: String,
    private val deletePermission: String,
    /** The name the entity's code has for it. */
    private val variable: String,
) {
    private val plurals = plural.replaceFirstChar { it.lowercase(Locale.ROOT) }
    private val words = EntityNames.words(entity).joinToString(" ")
    private val layer = "modules/${module.kebab}/${module.kebab}"
    private val sources = "src/main/kotlin/${module.pkg.replace('.', '/')}"
    private val tests = "src/test/kotlin/${module.app.pkg.replace('.', '/')}"
    private val prefix = EntityNames.camel(module.kebab) + plural

    // How the store of the entity breaks ties: the way of the sort, so that its index serves the order, or by the id
    // ascending, as a store generated before does.
    private var tie = "\"r.id asc\""

    @Suppress("LongMethod")
    fun edits(root: Path): List<FileEdit> {
        tie = tieOf(root.resolve("$layer-infrastructure/$sources/infrastructure/Jpa${entity}Store.kt"), tie)
        return listOf(
            row(),
            domain(),
            port(),
            useCases(),
            controller(root),
            configuration(),
            contracts(),
            memory(),
            apiTest(root),
        )
    }

    private fun domain() =
        FileEdit(
            "$layer-domain/$sources/domain/$entity.kt",
            "the deleted-at and deleted-by of $entity",
            marker = "val deletedAt",
            steps =
                listOf(
                    FileEdit.Step(
                        "    val updatedAt: Instant,\n) {",
                        "    val updatedAt: Instant,\n" +
                            "    /** When and by whom a deleted record was deleted: set only in the list of deleted records (`filter[deleted]=true`). */\n" +
                            "    val deletedAt: Instant? = null,\n    val deletedBy: UUID? = null,\n) {",
                        what = "the properties of $entity",
                    ),
                ),
        )

    @Suppress("LongMethod")
    private fun row() =
        FileEdit(
            "$layer-infrastructure/$sources/infrastructure/Jpa${entity}Store.kt",
            "the row of $entity is soft deletable, and its store restores and purges",
            marker = "SoftDeletable",
            steps =
                listOf(
                    FileEdit.Step(
                        "import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException\n",
                        "import com.eolentislabs.eolent.data.SoftDeletable\nimport com.eolentislabs.eolent.data.SoftDeleteFilters\n" +
                            "import com.eolentislabs.eolent.data.SoftDeleteOperations\nimport com.eolentislabs.eolent.data.SoftDeleteTarget\n" +
                            "import com.eolentislabs.eolent.data.SoftDeleteViews\nimport com.eolentislabs.eolent.data.SoftDeletion\n" +
                            "import com.eolentislabs.eolent.kernel.outbox.Outbox\n" +
                            "import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException\n" +
                            VersionedRows.IMPORT,
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "import jakarta.persistence.Column\n",
                        "import jakarta.persistence.Column\nimport jakarta.persistence.Embedded\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "import java.math.BigDecimal\n",
                        "import org.hibernate.annotations.Filter\nimport java.math.BigDecimal\n",
                        unless = "import org.hibernate.annotations.Filter\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "open class ${entity}Row(\n",
                        "// A delete keeps the row, hidden by this filter next to the tenant's (hub spec/soft-delete.md); restore and purge see it.\n" +
                            "@Filter(name = SoftDeleteFilters.NAME)\nopen class ${entity}Row(\n",
                        what = "the row class",
                    ),
                    FileEdit.Step(
                        "(\\) : \\w+\\(\\)) \\{\\n",
                        "\$1,\n" + VersionedRows.DECLARATION,
                        regex = true,
                        what = "the base class of the row",
                    ),
                    FileEdit.Step(
                        "    // Open, like every member of an entity, so Hibernate can make lazy proxies of it.\n",
                        "    // Who deleted the row and when; false and empty while it is live.\n    @field:Embedded\n" +
                            "    override var deletion: SoftDeletion = SoftDeletion()\n\n" +
                            "    // Open, like every member of an entity, so Hibernate can make lazy proxies of it.\n",
                        what = "the properties of the row",
                    ),
                    FileEdit.Step(
                        "(\\n    open fun to$entity\\(\\): $entity = $entity\\(.*)updatedAt\\)\\n",
                        "\$1updatedAt, deletion.deletedAt, deletion.deletedBy)\n",
                        regex = true,
                        what = "the conversion of the row",
                    ),
                    FileEdit.Step(
                        "class Jpa${entity}Store(\n    private val em: EntityManager,\n) :",
                        "class Jpa${entity}Store(\n    private val em: EntityManager,\n    private val softDelete: SoftDeleteOperations,\n" +
                            "    private val target: SoftDeleteTarget<${entity}Row>,\n) :",
                        what = "the constructor of the store",
                    ),
                    FileEdit.Step(
                        listAndCount(soft = false),
                        "    override fun restore(\n        id: UUID,\n        outbox: Outbox,\n    ): $entity = " +
                            "softDelete.restore(target, id, outbox).to$entity()\n\n" +
                            "    override fun purge(\n        id: UUID,\n        outbox: Outbox,\n    ) = softDelete.purge(target, id, outbox)\n\n" +
                            listAndCount(soft = true),
                        what = "the list and the count of the store",
                    ),
                    FileEdit.Step(
                        "            parameters[\"ids\"] = query.ids\n        }\n",
                        "            parameters[\"ids\"] = query.ids\n        }\n\n" +
                            "        if (query.deleted) conditions += \"r.deletion.isDeleted = true\"\n",
                        what = "the filter of the list",
                    ),
                ),
        )

    private fun listAndCount(soft: Boolean): String =
        if (soft) {
            """    override fun list(query: ${entity}Query): List<$entity> =
        viewOf(query) {
            val (where, parameters) = where(query, withPosition = true)
            val order = (query.sort.map { "r.${'$'}{it.property} ${'$'}{if (it.descending) "desc" else "asc"}" } + $tie).joinToString()
            val select = em.createQuery("select r from ${entity}Row r${'$'}where order by ${'$'}order", ${entity}Row::class.java)
            parameters.forEach { (name, value) -> select.setParameter(name, value) }
            select.setMaxResults(query.limit).resultList.map { it.to$entity() }
        }

    override fun count(query: ${entity}Query): Long =
        viewOf(query) {
            val (where, parameters) = where(query, withPosition = false)
            val count = em.createQuery("select count(r) from ${entity}Row r${'$'}where", Long::class.javaObjectType)
            parameters.forEach { (name, value) -> count.setParameter(name, value) }
            count.singleResult
        }

    // The list of deleted rows is the one place that sees them (SoftDeleteViews is the only code that lifts the filter).
    private fun <T> viewOf(
        query: ${entity}Query,
        read: () -> T,
    ): T = if (query.deleted) SoftDeleteViews.including(em, read) else read()
"""
        } else {
            """    override fun list(query: ${entity}Query): List<$entity> {
        val (where, parameters) = where(query, withPosition = true)
        val order = (query.sort.map { "r.${'$'}{it.property} ${'$'}{if (it.descending) "desc" else "asc"}" } + $tie).joinToString()
        val select = em.createQuery("select r from ${entity}Row r${'$'}where order by ${'$'}order", ${entity}Row::class.java)
        parameters.forEach { (name, value) -> select.setParameter(name, value) }
        return select.setMaxResults(query.limit).resultList.map { it.to$entity() }
    }

    override fun count(query: ${entity}Query): Long {
        val (where, parameters) = where(query, withPosition = false)
        val count = em.createQuery("select count(r) from ${entity}Row r${'$'}where", Long::class.javaObjectType)
        parameters.forEach { (name, value) -> count.setParameter(name, value) }
        return count.singleResult
    }
"""
        }

    private fun port() =
        FileEdit(
            "$layer-application/$sources/application/${entity}Store.kt",
            "restore and purge in the store of $entity, and the deleted flag of its query",
            marker = "fun restore(",
            steps =
                listOf(
                    FileEdit.Step(
                        "import ${module.pkg}.domain.$entity\n",
                        "import com.eolentislabs.eolent.kernel.outbox.Outbox\nimport ${module.pkg}.domain.$entity\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "    fun list(query: ${entity}Query): List<$entity>\n",
                        "    /** Brings a deleted $words back; one that is not deleted does not exist for this call (NotFoundException). */\n" +
                            "    fun restore(\n        id: UUID,\n        outbox: Outbox,\n    ): $entity\n\n" +
                            "    /** Removes a deleted $words for good, with its files and secrets; one that is not deleted is NotFoundException. */\n" +
                            "    fun purge(\n        id: UUID,\n        outbox: Outbox,\n    )\n\n" +
                            "    fun list(query: ${entity}Query): List<$entity>\n",
                        what = "the store port",
                    ),
                    FileEdit.Step(
                        "    val ids: List<UUID> = emptyList(),\n",
                        "    val ids: List<UUID> = emptyList(),\n" +
                            "    /** The deleted rows instead of the live ones (the API allows it only for who holds Restore or Purge). */\n" +
                            "    val deleted: Boolean = false,\n",
                        what = "the query",
                    ),
                ),
        )

    private fun useCases() =
        FileEdit(
            "$layer-application/$sources/application/$plural.kt",
            "restore and purge in the use cases of $plural",
            marker = "fun restore(",
            steps =
                listOf(
                    FileEdit.Step(
                        "    /** A page of [query]",
                        "    /** Brings a deleted $words back; one that is not deleted is not found. */\n" +
                            "    fun restore(id: String): $entity = unitOfWork.run { outbox -> store.restore(identifier(id), outbox) }\n\n" +
                            "    /** Removes a deleted $words for good; one that is not deleted is not found. Nothing can be restored afterwards. */\n" +
                            "    fun purge(id: String) = unitOfWork.run { outbox -> store.purge(identifier(id), outbox) }\n\n" +
                            "    private fun identifier(id: String): UUID = runCatching { UUID.fromString(id) }.getOrNull() ?: throw NotFoundException()\n\n" +
                            "    /** A page of [query]",
                        what = "the use cases",
                    ),
                ),
        )

    @Suppress("LongMethod")
    private fun controller(root: Path): FileEdit {
        val file = "$layer-api/$sources/api/${plural}Controller.kt"
        val text =
            root
                .resolve(file)
                .takeIf(Files::isRegularFile)
                ?.let(Files::readString)
                .orEmpty()
        // What a response is turned into when the entity has secrets (`.response()`), read from its own get.
        val respond =
            Regex("return found(\\S*)\\r?\\n")
                .find(text)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        val posts = "import org.springframework.web.bind.annotation.PostMapping\n"
        // With secrets the API answers a class of its own, which shows when and by whom a row was deleted too.
        val shown =
            if (respond.isEmpty()) {
                emptyList()
            } else {
                listOf(
                    FileEdit.Step(
                        "    val updatedAt: Instant,\n)\n",
                        "    val updatedAt: Instant,\n" + SoftAnswer.PROPERTIES + ")\n",
                        what = "the properties of the answer",
                    ),
                    FileEdit.Step(
                        "version, createdAt, updatedAt)\n",
                        "version, createdAt, updatedAt${SoftAnswer.ARGUMENTS})\n",
                        what = "what the answer is made of",
                    ),
                )
            }
        // An entity with long text has an item of its own for its lists: it takes the two values of a deleted record too.
        // This comes after the answer of an entity with secrets, whose class by then no longer ends as the item's does.
        val listItem =
            if ("data class ${entity}ListItem(" !in text) {
                emptyList()
            } else {
                listOf(
                    FileEdit.Step(
                        "    val updatedAt: Instant,\n)\n\nprivate fun ",
                        "    val updatedAt: Instant,\n    val deletedAt: Instant?,\n    val deletedBy: UUID?,\n)\n\nprivate fun ",
                        what = "the item of the list",
                    ),
                    FileEdit.Step(
                        "        updatedAt = updatedAt,\n",
                        "        updatedAt = updatedAt,\n        deletedAt = deletedAt,\n        deletedBy = deletedBy,\n",
                        what = "the mapping of the item of the list",
                    ),
                )
            }
        return FileEdit(
            file,
            "restore and purge on $plural, and filter[deleted] on its list",
            marker = "actions/restore",
            steps =
                listOf(
                    FileEdit.Step(
                        "import com.eolentislabs.eolent.web.api.ListRequest\n",
                        "import com.eolentislabs.eolent.web.api.ListRequest\nimport com.eolentislabs.eolent.web.api.SoftDeleteEndpoints\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "import org.springframework.web.bind.annotation.PathVariable\n",
                        "import org.springframework.web.bind.annotation.PathVariable\n$posts",
                        unless = posts,
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "    private val cursors: ListCursors,\n) {",
                        "    private val cursors: ListCursors,\n    private val deletedList: SoftDeleteEndpoints,\n) {",
                        what = "the constructor of the controller",
                    ),
                    FileEdit.Step(
                        "ListFilter(\"id\", ListFilterType.UUID)",
                        "ListFilter(\"id\", ListFilterType.UUID)",
                        what = "the list's filters",
                    ),
                    FileEdit.Step(
                        "(@EolentList\\(.*?)\\], searchable = true\\)",
                        "\$1, ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)], searchable = true)",
                        regex = true,
                        what = "the filters of the list",
                    ),
                    FileEdit.Step(
                        "                ids = request.equal[\"id\"].orEmpty().map { it as UUID },\n",
                        "                ids = request.equal[\"id\"].orEmpty().map { it as UUID },\n" +
                            "                // filter[deleted]=true lists the deleted rows, for who holds Restore or Purge (403 for anyone else).\n" +
                            "                deleted = deletedList.requestsDeleted(request, RESTORE, PURGE),\n",
                        what = "the query of the list",
                    ),
                    FileEdit.Step(
                        "\n    private companion object {",
                        "\n    @PostMapping(\"/api/v1/$path/{${variable}Id}/actions/restore\")\n" +
                            "    @EolentOperation(\"${prefix}Restore\")\n    fun restore(\n        @PathVariable ${variable}Id: String,\n" +
                            "        response: HttpServletResponse,\n    ): $entity {\n" +
                            "        val restored = $plurals.restore(${variable}Id)\n" +
                            "        Versions.setETag(response, restored.version)\n        return restored$respond\n    }\n\n" +
                            "    @PostMapping(\"/api/v1/$path/{${variable}Id}/actions/purge\")\n    @EolentOperation(\"${prefix}Purge\")\n" +
                            "    fun purge(\n        @PathVariable ${variable}Id: String,\n        response: HttpServletResponse,\n    ) {\n" +
                            "        $plurals.purge(${variable}Id)\n        response.status = NO_CONTENT\n    }\n\n    private companion object {",
                        what = "the end of the controller",
                    ),
                    FileEdit.Step(
                        "        const val NO_CONTENT = 204\n",
                        "        const val NO_CONTENT = 204\n        const val RESTORE = \"${module.pascal}.$plural.Restore\"\n" +
                            "        const val PURGE = \"${module.pascal}.$plural.Purge\"\n",
                        what = "the constants of the controller",
                    ),
                ) + shown + listItem,
        )
    }

    private fun configuration() =
        FileEdit(
            "$layer-api/$sources/api/${entity}Configuration.kt",
            "the target of the deleted rows and the store of $entity with it",
            marker = "SoftDeleteTarget",
            steps =
                listOf(
                    FileEdit.Step(
                        "import com.eolentislabs.eolent.kernel.audit.AuditTrail\n",
                        "import com.eolentislabs.eolent.data.SoftDeleteOperations\nimport com.eolentislabs.eolent.data.SoftDeleteTarget\n" +
                            "import com.eolentislabs.eolent.kernel.audit.AuditTrail\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "import ${module.pkg}.infrastructure.Jpa${entity}Store\n",
                        "import ${module.pkg}.infrastructure.Jpa${entity}Store\nimport ${module.pkg}.infrastructure.${entity}Row\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "    @Bean\n    fun ${variable}Store(em: EntityManager): ${entity}Store = Jpa${entity}Store(em)\n",
                        "    // The deleted rows of this entity: the start checks it against the manifest's softDelete, and the daily job purges them.\n" +
                            "    @Bean\n    fun ${variable}SoftDeleteTarget(): SoftDeleteTarget<${entity}Row> = " +
                            "SoftDeleteTarget(${entity}Row::class.java, \"${module.kebab}\", \"$entity\")\n\n" +
                            "    @Bean\n    fun ${variable}Store(\n        em: EntityManager,\n        softDelete: SoftDeleteOperations,\n" +
                            "        target: SoftDeleteTarget<${entity}Row>,\n    ): ${entity}Store = Jpa${entity}Store(em, softDelete, target)\n",
                        what = "the store bean",
                    ),
                ),
        )

    private fun contracts() =
        FileEdit(
            "$layer-contracts/$sources/contracts/${plural}Permissions.kt",
            "the Restore and Purge permissions of $plural",
            marker = "RESTORE",
            steps =
                listOf(
                    FileEdit.Step(
                        "    const val DELETE = \"${module.pascal}.$plural.$deletePermission\"\n",
                        "    const val DELETE = \"${module.pascal}.$plural.$deletePermission\"\n" +
                            "    const val RESTORE = \"${module.pascal}.$plural.Restore\"\n    const val PURGE = \"${module.pascal}.$plural.Purge\"\n",
                        what = "the permissions",
                    ),
                ),
        )

    private fun memory() =
        FileEdit(
            "$tests/Memory${entity}Store.kt",
            "the in-memory store of $entity keeps what a delete removes",
            optional = true,
            marker = "val deleted",
            steps =
                listOf(
                    FileEdit.Step(
                        "import ${module.pkg}.application.${entity}Query\n",
                        "import com.eolentislabs.eolent.kernel.errors.NotFoundException\nimport com.eolentislabs.eolent.kernel.outbox.Outbox\n" +
                            "import ${module.pkg}.application.${entity}Query\n",
                        what = "the imports",
                    ),
                    FileEdit.Step(
                        "    val rows: MutableList<$entity> = mutableListOf()\n",
                        "    val rows: MutableList<$entity> = mutableListOf()\n\n" +
                            "    /** The rows a delete kept (a real store hides them, and keeps them until they are restored or purged). */\n" +
                            "    val deleted: MutableList<$entity> = mutableListOf()\n",
                        what = "the rows",
                    ),
                    FileEdit.Step(
                        "    override fun remove(id: UUID) {\n        check(rows.removeIf { it.id == id }) { \"no $words \$id\" }\n",
                        "    // The delete keeps the row, as the real store does: it is out of the live rows and in the deleted ones.\n" +
                            "    override fun remove(id: UUID) {\n        val row = checkNotNull(rows.firstOrNull { it.id == id }) { \"no $words \$id\" }\n        rows.remove(row)\n        deleted += row\n",
                        what = "the remove of the in-memory store",
                    ),
                    FileEdit.Step(
                        "    override fun list(query: ${entity}Query)",
                        "    override fun restore(\n        id: UUID,\n        outbox: Outbox,\n    ): $entity {\n" +
                            "        val row = deleted.firstOrNull { it.id == id } ?: throw NotFoundException()\n        deleted.remove(row)\n" +
                            "        rows += row\n        return row\n    }\n\n" +
                            "    override fun purge(\n        id: UUID,\n        outbox: Outbox,\n    ) {\n" +
                            "        if (!deleted.removeIf { it.id == id }) throw NotFoundException()\n    }\n\n" +
                            "    override fun list(query: ${entity}Query)",
                        what = "the in-memory store",
                    ),
                    FileEdit.Step(
                        "        return rows\n            .filter {",
                        "        return (if (query.deleted) deleted else rows)\n            .filter {",
                        what = "the filters of the in-memory store",
                    ),
                ),
        )

    private fun apiTest(root: Path): FileEdit {
        // The test texts are words, or one letter each where the naming field is short: the delete test's own tells which.
        val text =
            root
                .resolve("$tests/${plural}ApiTest.kt")
                .takeIf(Files::isRegularFile)
                ?.let(Files::readString)
                .orEmpty()
        val gone =
            Regex(
                "is deleted with the version it was read at`\\(\\) \\{\\s+val \\(id, etag\\) = create\\(\"([^\"]*)\"\\)",
            ).find(text)
        val kept = if (gone?.groupValues?.get(1)?.length == 1) "4" else "kept"
        return FileEdit(
            "$tests/${plural}ApiTest.kt",
            "a test of delete, the deleted list, restore and purge",
            optional = true,
            marker = "kept, listed as deleted",
            steps =
                listOf(
                    FileEdit.Step(
                        "(?s)(        @Test\n        fun `a [^`]* is deleted with the version it was read at`\\(\\) \\{\n.*?\n        \\}\n)",
                        "\$1\n        @Test\n        fun `a deleted $words is kept, listed as deleted, restored or purged (hub spec soft-delete)`() {\n" +
                            "            val (id, etag) = create(\"$kept\")\n" +
                            "            val get = { client.get().uri(\"/api/v1/$path/\$id\").header(\"Authorization\", \"Bearer \$token\").exchange() }\n" +
                            "            val deleted = {\n                client\n                    .get()\n" +
                            "                    .uri(\"/api/v1/$path?filter[deleted]=true&filter[id]=\$id\")\n" +
                            "                    .header(\"Authorization\", \"Bearer \$token\")\n                    .exchange()\n" +
                            "                    .expectStatus()\n                    .isOk\n                    .returnResult(Map::class.java)\n" +
                            "                    .responseBody!![\"items\"] as List<*>\n            }\n" +
                            "            val action = { verb: String -> client.post().uri(\"/api/v1/$path/\$id/actions/\$verb\")" +
                            ".header(\"Authorization\", \"Bearer \$token\").exchange() }\n" +
                            "            client.delete().uri(\"/api/v1/$path/\$id\").header(\"Authorization\", \"Bearer \$token\")" +
                            ".header(\"If-Match\", etag).exchange().expectStatus().isNoContent\n" +
                            "            // Hidden everywhere but the list of deleted rows, which says when and by whom.\n" +
                            "            get().expectStatus().isNotFound\n            assertEquals(1, deleted().size)\n" +
                            "            assertNotNull((deleted().single() as Map<*, *>)[\"deletedAt\"])\n" +
                            "            // Restored: the same row, live again; a second restore finds nothing deleted.\n" +
                            "            action(\"restore\").expectStatus().isOk\n            get().expectStatus().isOk\n" +
                            "            assertEquals(0, deleted().size)\n            action(\"restore\").expectStatus().isNotFound\n" +
                            "            // Purged: gone for good, with nothing left to restore.\n" +
                            "            val live = client.get().uri(\"/api/v1/$path/\$id\").header(\"Authorization\", \"Bearer \$token\")" +
                            ".exchange().returnResult(Map::class.java)\n" +
                            "            client.delete().uri(\"/api/v1/$path/\$id\").header(\"Authorization\", \"Bearer \$token\")" +
                            ".header(\"If-Match\", assertNotNull(live.responseHeaders.eTag)).exchange().expectStatus().isNoContent\n" +
                            "            action(\"purge\").expectStatus().isNoContent\n            assertEquals(0, deleted().size)\n" +
                            "            action(\"restore\").expectStatus().isNotFound\n            action(\"purge\").expectStatus().isNotFound\n" +
                            "        }\n",
                        regex = true,
                        what = "the test of the delete",
                    ),
                ),
        )
    }
}
