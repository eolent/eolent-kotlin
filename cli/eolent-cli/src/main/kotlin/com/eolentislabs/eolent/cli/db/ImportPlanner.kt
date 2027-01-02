package com.eolentislabs.eolent.cli.db

/** A table that an earlier import of another module holds, from that module's report. */
internal data class EarlierTable(
    val module: String,
    val entity: String?,
    val key: String?,
)

internal data class PlanInput(
    val module: String,
    val schema: DbSchema,
    val chosen: Collection<String>?,
    val previous: ImportReport?,
    val description: ImportDescription?,
    val earlier: Map<String, EarlierTable>,
    /** The modules that have a report, which a description may name before a table. */
    val modules: Set<String> = emptySet(),
)

/**
 * Makes the report from what the reader found: what Eolent proposes, then the description's names, and over both what
 * the owner changed in the report before. The same database, report and description give the same report. The rules are
 * those of eolent-dotnet's planner; what only MySQL needs is in [MySqlReport].
 */
@Suppress("TooManyFunctions", "LargeClass") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
internal object ImportPlanner {
    // The uses of a column that the API shows as a value of the record.
    private val SHOWN = setOf("field", "readOnly")

    // The types of the report that a list can be sorted by.
    private val SORTABLE = setOf("string", "int", "long", "decimal", "date", "datetime")
    private val SORTED_BY_DEFAULT = setOf("date", "datetime", "decimal")
    private val NEXTVAL = Regex("""nextval\('([^']+)'""")
    private const val IDENTIFIER = AdoptionMarks.IDENTIFIER
    private const val VERSION = AdoptionMarks.VERSION

    private const val FIELD = "field"
    private const val READ_ONLY = "readOnly"
    private const val REFERENCE = "reference"
    private const val KEY = "key"
    private const val SKIP = ImportReport.SKIP
    private const val IMPORT = ImportReport.IMPORT

    private const val DECIMAL_PRECISION = 28
    private const val UUID_BYTES = 16

    // Filling writes every row anew and builds one index over 16 bytes a row.
    private const val EXTRA_BYTES_PER_ROW = 45L

    private val DJANGO_TABLES =
        setOf("django_migrations", "django_content_type", "django_session", "django_admin_log", "django_site")

    private val CREATED_NAMES =
        setOf("createdat", "createdon", "created", "datecreated", "createddate", "creationdate", "datacriacao", "datacadastro")

    private val UPDATED_NAMES =
        setOf(
            "updatedat",
            "updatedon",
            "updated",
            "modifiedat",
            "modifiedon",
            "modified",
            "datemodified",
            "dateupdated",
            "lastmodified",
            "lastupdated",
            "dataedicao",
            "dataalteracao",
            "dataatualizacao",
        )

    private val OWN_PROPERTIES = setOf("id", "version", "createdAt", "updatedAt", "deletedAt", "deletedBy")

    private val QUESTIONS =
        listOf(
            "insertsWithoutColumnList" to
                "Does any code insert without a column list (INSERT INTO t VALUES (...)) or read by column position " +
                "(SELECT * mapped by index)? A new column breaks both.",
            "ormDropsUnknownColumns" to
                "Does the other application's ORM compare its model with the database and drop or refuse columns it does " +
                "not know (schema update, push or validate at deploy)?",
            "copiesByPosition" to
                "Does any report, ETL job or replication copy these tables by column position or with a fixed column list?",
            "triggers" to "Are there triggers on these tables that filling the new column would fire with an effect that matters?",
        )

    // What is known of every Django application, so that the owner is not asked. Whether something copies the tables by
    // position, and what their triggers do, no framework tells.
    private val DJANGO_ANSWERS =
        mapOf(
            "insertsWithoutColumnList" to
                "Django's ORM names every column it reads and writes. Only SQL written by hand in the application (raw(), " +
                "cursor.execute()) can differ: look for it.",
            "ormDropsUnknownColumns" to
                "Django's migrations compare the models with the earlier migrations, never with the database, so they do " +
                "not see a column that was added beside them.",
        )

    // The reasons the reader itself gives for leaving a table or column out: they go when they no longer hold.
    private const val COLUMNS_FOR_A_PREFIX = 3
    private const val CODE_LENGTH = 3
    private const val SHORT_TEXT = 255

    private const val NOT_CHOSEN = "not chosen (--tables)"

    private const val LEFT_OUT = " is left out: "

    /** An entity that lost a table is said, not asked: nothing is generated for it, and the rest is. */
    fun isLeftOut(problem: String): Boolean = problem.startsWith("the entity ") && LEFT_OUT in problem

    // Without --tables a repeat proposes nothing for the tables that an earlier choice left out.
    private fun stillChosen(input: PlanInput): PlanInput {
        if (input.chosen != null) return input
        val outside =
            input.previous
                ?.tables
                .orEmpty()
                .filter { it.decision == SKIP && it.reason == NOT_CHOSEN }
                .map { it.table }
                .toSet()
        return if (outside.isEmpty()) {
            input
        } else {
            input.copy(
                chosen =
                    input.schema.tables
                        .map { it.name }
                        .filterNot { it in outside },
            )
        }
    }

    private val AUTOMATIC_REASONS =
        listOf(
            "no primary key",
            "a composite primary key",
            "its primary key",
            "imported by the module",
            "the type ",
            "foreign key to ",
            "the reference to ",
            "a partitioned table",
            "a foreign table",
            "a temporal table",
            "a memory-optimized table",
            "an external table",
        )

    fun plan(input: PlanInput): ImportReport {
        val plain = stillChosen(input).copy(description = null, previous = null)
        val now = propose(plain)
        input.description?.let { describe(now, it, input.modules) }
        // The merge changes what it is given, and reads an untouched proposal beside it.
        val auto = propose(plain)
        val result = input.previous?.let { merge(it, auto, now, input) } ?: now
        finish(result, auto, input)
        return result
    }

    private fun propose(input: PlanInput): ImportReport {
        val schema = input.schema
        val django = schema.tables.any { it.name == "django_migrations" }
        val report =
            ImportReport(
                module = input.module,
                database = schema.kind.provider,
                serverVersion = schema.serverVersion,
                schema = schema.schema,
                django = django,
                driver = schema.driver,
                compatibility =
                    QUESTIONS
                        .map { (id, question) ->
                            val why = DJANGO_ANSWERS[id]?.takeIf { django }
                            ReportQuestion(id, question, why?.let { "safe" }, why)
                        }.toMutableList(),
            )

        schema.views.forEach { report.tables += ReportTable(table = it, decision = SKIP, reason = "a view") }
        schema.tables.forEach { report.tables += proposeTable(input, it, django) }
        report.tables.sortBy { it.table }

        val imported = schema.tables.filter { report.table(it.name)!!.decision == IMPORT }.sortedBy { it.name }
        val parents = parents(schema, imported)
        val prefix = if (django) null else Naming.commonPrefix(imported.map { it.name }, 2)
        report.entities = proposeEntities(schema, imported, parents, prefix, django)
        val rootless = rootless(parents)

        imported.forEach { table ->
            val entry = report.table(table.name)!!
            val columnPrefix = columnPrefix(table)
            table.columns.filterNot { it.name == IDENTIFIER || it.name == VERSION }.forEach {
                entry.columns += column(input, report, table, it, columnPrefix, table.name in parents, rootless)
            }
            entry.adoption = adoption(schema, table, table.name in parents, report.module)
        }

        report.entities.forEach { entity ->
            entity.displayField = displayField(report, entity)
            lists(report, entity)
        }
        return report
    }

    private fun proposeTable(
        input: PlanInput,
        table: DbTable,
        django: Boolean,
    ): ReportTable {
        // The index of the adoption is not the other application's rule, so an adopted table reads as before.
        val uniques = table.uniques.filterNot { IDENTIFIER in it.columns }.map { it.columns }
        val entry =
            ReportTable(
                table = table.name,
                comment = table.comment,
                rows = table.rows,
                rowsExact = table.rowsExact,
                bytes = table.bytes,
                engine = table.engine,
                triggers = table.triggers.takeIf { it.isNotEmpty() }?.toList(),
                checks = table.checks.takeIf { it.isNotEmpty() }?.map { it.definition },
                indexed = table.leadingColumns.sorted().takeIf { it.isNotEmpty() },
                unique = uniques.takeIf { it.isNotEmpty() },
            )
        val reason =
            whyNot(input.schema.kind, table, django)
                ?: NOT_CHOSEN.takeIf { input.chosen != null && table.name !in input.chosen }
                ?: input.earlier[table.name]?.let { "imported by the module ${it.module}" }
        if (reason != null) {
            entry.decision = SKIP
            entry.reason = reason
        } else {
            val key = table.column(table.primaryKey[0])!!
            entry.key =
                ReportKey(
                    key.name,
                    fieldType(input.schema.kind, key)!!,
                    key.type,
                    key.identity || key.default != null,
                    key.default != null,
                )
        }
        return entry
    }

    /** Why a table cannot be an entity; null when it can. */
    private fun whyNot(
        kind: DbKind,
        table: DbTable,
        django: Boolean,
    ): String? {
        val name = table.name
        return when {
            django && (name in DJANGO_TABLES || name.startsWith("auth_")) -> {
                "Django's own table"
            }

            name.startsWith("__EFMigrations") || name == "flyway_schema_history" || name == "sysdiagrams" -> {
                "a migration tool's own table"
            }

            table.unsupported != null -> {
                table.unsupported
            }

            table.primaryKey.isEmpty() -> {
                "no primary key"
            }

            table.primaryKey.size > 1 -> {
                "a composite primary key"
            }

            else -> {
                val key = table.column(table.primaryKey[0])!!
                "its primary key has the type ${key.type}, which is not supported"
                    .takeUnless { fieldType(kind, key) in setOf("string", "int", "long", "guid") }
            }
        }
    }

    /** The API type of a column; null when the type is not supported. */
    fun fieldType(
        kind: DbKind,
        column: DbColumn,
    ): String? =
        when {
            column.baseType == "date" -> "date"
            kind == DbKind.POSTGRESQL -> postgreSqlType(column)
            else -> mySqlType(column)
        }

    private fun postgreSqlType(column: DbColumn): String? =
        when (column.baseType) {
            "varchar", "text", "bpchar" -> "string"
            "int2", "int4" -> "int"
            "int8" -> "long"
            "numeric" -> "decimal".takeIf { (column.precision ?: 0) <= DECIMAL_PRECISION }
            "bool" -> "bool"
            "timestamp", "timestamptz" -> "datetime"
            "uuid" -> "guid"
            else -> null
        }

    private fun mySqlType(column: DbColumn): String? =
        when (column.baseType) {
            "char", "varchar", "tinytext", "text", "mediumtext", "longtext", "enum" -> "string"
            "tinyint1", "bit1" -> if (column.otherThanYesNo) "int" else "bool"
            "tinyint", "smallint", "mediumint" -> "int"
            "int" -> if (column.unsigned) "long" else "int"
            "bigint" -> "long".takeUnless { column.overflowsLong }
            "decimal" -> "decimal".takeIf { (column.precision ?: 0) <= DECIMAL_PRECISION }
            "datetime", "timestamp" -> "datetime"
            "binary" -> "guid".takeIf { column.length == UUID_BYTES }
            else -> null
        }

    private fun parents(
        schema: DbSchema,
        imported: List<DbTable>,
    ): Map<String, String> {
        val names = imported.map { it.name }.toSet()
        return schema.sharedKeys.filter { it.child in names && it.parent in names }.associate { it.child to it.parent }
    }

    @Suppress("CyclomaticComplexMethod") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    private fun proposeEntities(
        schema: DbSchema,
        imported: List<DbTable>,
        parents: Map<String, String>,
        prefix: String?,
        django: Boolean,
    ): MutableList<ReportEntity> {
        fun name(table: String) =
            if (django) {
                Naming.entity(table, table.substring(0, table.indexOf('_') + 1).ifEmpty { null }, singular = false)
            } else {
                Naming.entity(table, prefix, singular = true)
            }

        fun chain(table: String): List<String> {
            val chain = mutableListOf(table)
            while (true) {
                val parent = parents[chain[0]]?.takeUnless { it in chain } ?: return chain
                chain.add(0, parent)
            }
        }

        val chains = imported.associate { it.name to chain(it.name) }
        val entities = mutableListOf<ReportEntity>()
        imported.filterNot { it.name in parents }.forEach { root ->
            val below = imported.filter { it.name != root.name && chains.getValue(it.name)[0] == root.name }
            if (below.isEmpty()) {
                entities += ReportEntity(name = name(root.name), root = root.name)
                return@forEach
            }

            // Django's model inheritance names the key of a child <parent>_ptr_id; another table that shares the key
            // beside such children is a part of them.
            val subclasses = if (django) below.filter { it.primaryKey[0].endsWith("_ptr_id") } else emptyList()
            val optional =
                if (subclasses.isEmpty()) {
                    emptyList()
                } else {
                    below.filter { table ->
                        table !in subclasses && parents[table.name] == root.name && below.all { parents[it.name] != table.name }
                    }
                }
            (below - optional.toSet()).forEach { child ->
                entities +=
                    ReportEntity(
                        name = name(child.name),
                        root = root.name,
                        requiredParts = chains.getValue(child.name).drop(1),
                        optionalParts = optional.map { part(schema, root, it.name) }.toMutableList(),
                    )
            }
            entities +=
                ReportEntity(
                    name = name(root.name),
                    root = root.name,
                    rootOnly = true,
                    note = "every row of the root, read-only, for references to the record itself",
                )
        }

        val used = mutableSetOf<String>()
        entities.forEach { entity ->
            val name = entity.name
            var number = 2
            while (!used.add(entity.name)) entity.name = name + number++
            entity.plural = Naming.plural(entity.name)
        }
        return entities
    }

    // The tables whose chain of shared keys never reaches a root: they refer to each other, or share the key of tables
    // that do.
    private fun rootless(parents: Map<String, String>): Set<String> = parents.keys.filter { loop(parents, it) != null }.toSet()

    // The cycle that the chain of shared keys from [table] ends in; null when it reaches a root.
    private fun loop(
        parents: Map<String, String>,
        table: String,
    ): List<String>? {
        val path = mutableListOf(table)
        while (true) {
            val parent = parents[path.last()] ?: return null
            val at = path.indexOf(parent)
            if (at >= 0) return path.drop(at).sorted()
            path += parent
        }
    }

    // Said while one of them is still to be imported: nothing else would show that no entity holds it.
    private fun keyCycles(
        report: ImportReport,
        auto: ImportReport,
        schema: DbSchema,
    ): List<String> {
        val parents = parents(schema, schema.tables.filter { auto.table(it.name)!!.decision == IMPORT })
        return rootless(parents)
            .sorted()
            .groupBy { loop(parents, it)!! }
            .filterValues { tables -> tables.any { report.table(it)?.decision == IMPORT } }
            .map { (cycle, tables) ->
                val hanging = tables - cycle.toSet()
                val others = if (hanging.isEmpty()) "" else " or for ${hanging.joinToString(", ")}, which share their key"
                "${cycle.joinToString(" and ")}: their primary keys refer to each other, so none of them can be the root of a " +
                    "record and no entity is proposed for them$others. Leave them all out (decision: skip), or drop one of these " +
                    "foreign keys and import again"
            }
    }

    // The codes of the root that tell one of the other tables from the rest: all its rows have one value, and the tables do
    // not all have that one.
    private fun evidence(
        schema: DbSchema,
        root: String,
        children: List<String>,
        own: String,
    ): String {
        val keys = schema.sharedKeys.filter { it.child in children }

        fun tells(column: String) = keys.flatMap { it.seenWith[column]?.keys.orEmpty() }.distinct().size > 1
        return keys
            .filter { it.child != own }
            .flatMap { shared ->
                shared.seenWith.filter { it.value.size == 1 && tells(it.key) }.map { (column, codes) ->
                    "${shared.child} has rows where $root.$column is ${codes.keys.first()}"
                }
            }.sorted()
            .joinToString("; ")
    }

    private fun part(
        schema: DbSchema,
        root: DbTable,
        table: String,
    ): ReportPart {
        val part = ReportPart(table = table)
        val seen =
            schema.sharedKeys
                .find { it.child == table }
                ?.seenWith
                ?.entries
                ?.firstOrNull { it.value.size == 1 }
        if (seen != null && root.column(seen.key) != null) {
            part.chosenBy = Naming.property(seen.key, null, false)
            part.value = seen.value.keys.first()
        }
        return part
    }

    @Suppress("CyclomaticComplexMethod", "LongParameterList")
    private fun column(
        input: PlanInput,
        report: ImportReport,
        table: DbTable,
        column: DbColumn,
        prefix: String?,
        isPart: Boolean,
        rootless: Set<String>,
    ): ReportColumn {
        val kind = input.schema.kind
        val entry =
            ReportColumn(column = column.name, databaseType = column.type, nullable = column.nullable, default = column.default)
        if (table.primaryKey[0] == column.name) {
            entry.use = KEY
            entry.reason =
                when {
                    isPart -> "shared with the root"
                    fieldType(kind, column) == "guid" -> "the identifier of the API"
                    else -> "the key inside the database, never in the API"
                }
            return entry
        }

        val link = table.foreignKeys.find { column.name in it.columns }
        val type = fieldType(kind, column)
        when {
            Sensitive.looksSecret(column.name) -> {
                entry.use = "secret"
                entry.reason = "looks like a secret: left out of the API"
            }

            link != null -> {
                reference(input, report, entry, link, rootless)
            }

            type == null -> {
                entry.use = SKIP
                entry.reason = "the type ${column.type} is not supported" + MySqlReport.unsupported(column)
            }

            column.computed -> {
                entry.use = READ_ONLY
                entry.reason = "computed by the database"
            }

            column.identity -> {
                entry.use = READ_ONLY
                entry.reason = "generated by the database"
            }

            column.maintained -> {
                entry.use = READ_ONLY
                entry.reason = "the database sets it on every change"
            }
        }

        // The type of a hidden enum, and its default, would list the values all the same.
        if (column.baseType == "enum" && column.codes == null) {
            entry.databaseType = "enum"
            entry.default = null
        }

        if (entry.use == FIELD || entry.use == READ_ONLY || entry.use == REFERENCE) {
            shape(kind, entry, column, prefix, type)
            MySqlReport.remark(column, type)?.takeIf { entry.use != REFERENCE }?.let { entry.reason = it }
        }

        val given = column.default != null || column.identity || column.computed || column.nullable
        if (!given) {
            entry.required = ReportRequired()
        } else if (column.default != null && entry.timestamp?.role == "updatedAt") {
            entry.required = ReportRequired(needed = false)
        }
        return entry
    }

    // What an entry that is shown in the API says of its value.
    @Suppress("ComplexCondition") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    private fun shape(
        kind: DbKind,
        entry: ReportColumn,
        column: DbColumn,
        prefix: String?,
        type: String?,
    ) {
        val reference = entry.use == REFERENCE
        entry.property = propertyName(column.name, prefix, reference)
        entry.type = if (reference) "guid" else type
        entry.confirmName = Naming.needsConfirmation(column.name)
        if (!reference) {
            entry.length = column.length.takeIf { type == "string" }
            entry.precision = column.precision
            entry.scale = column.scale
            val zoned = if (kind == DbKind.MYSQL) column.baseType == "timestamp" else column.baseType == "timestamptz"
            if (type == "datetime" && !zoned) entry.zone = "configured (UTC by default)"
            entry.codes = column.codes?.map { ReportCode(it) }?.toMutableList()
        }

        val flat = Naming.words(column.name).joinToString("")
        if ((type == "datetime" || type == "date") && (flat in CREATED_NAMES || flat in UPDATED_NAMES)) {
            entry.timestamp = ReportTimestamp(if (flat in CREATED_NAMES) "createdAt" else "updatedAt")
        }
    }

    // A property of the name of one that every entity has takes "source" in front.
    fun propertyName(
        column: String,
        prefix: String?,
        reference: Boolean,
    ): String {
        val property = Naming.property(column, prefix, reference)
        return if (property in OWN_PROPERTIES) "source" + property.replaceFirstChar { it.uppercaseChar() } else property
    }

    fun columnPrefix(table: DbTable): String? =
        Naming.commonPrefix(table.columns.filterNot { it.name.startsWith("eolent_") }.map { it.name }, COLUMNS_FOR_A_PREFIX)

    private fun reference(
        input: PlanInput,
        report: ImportReport,
        entry: ReportColumn,
        link: DbForeignKey,
        rootless: Set<String>,
    ) {
        val own = link.schema == input.schema.schema
        val target = if (own) report.table(link.table) else null
        val earlier = input.earlier[if (own) link.table else link.schema + "." + link.table]
        val single = link.columns.size == 1
        // A reference is resolved by the primary key: a foreign key to another unique column holds a value of that column.
        val onKey = single && (target?.key?.column ?: earlier?.key) == link.referencedColumns[0]
        // A table without an entity gives nothing to refer to.
        val usable = target?.decision == IMPORT && link.table !in rootless
        if (usable && onKey) {
            entry.use = REFERENCE
            entry.references = ReportReference(link.table)
        } else if (onKey && earlier?.entity != null) {
            entry.use = REFERENCE
            entry.references = ReportReference(link.table, earlier.module, earlier.entity)
        } else {
            val why = whyNoReference(single, usable, earlier, target)
            entry.use = SKIP
            entry.reason = "foreign key to ${link.table}: $why; its value is the other application's key and is not shown"
        }
    }

    private fun whyNoReference(
        single: Boolean,
        usable: Boolean,
        earlier: EarlierTable?,
        target: ReportTable?,
    ): String =
        when {
            !single -> "a foreign key over several columns"
            usable || earlier?.entity != null -> "it refers to a column that is not the primary key"
            earlier != null -> "the module ${earlier.module} has no entity over every row of that table"
            target?.decision == IMPORT -> "no entity is proposed for that table"
            else -> "it refers to a table that is not imported (import that table too to get a reference)"
        }

    private fun adoption(
        schema: DbSchema,
        table: DbTable,
        isPart: Boolean,
        module: String,
    ): ReportAdoption {
        val kind = schema.kind
        val existing = table.column(IDENTIFIER)
        val uuidKey = fieldType(kind, table.column(table.primaryKey[0])!!) == "guid"
        var identifier =
            when {
                isPart -> "none"
                uuidKey -> "key"
                else -> "add"
            }
        if (identifier == "add" && existing != null && !AdoptionMarks.addedIdentifier(kind, table, module)) {
            val reusable =
                fieldType(kind, existing) == "guid" &&
                    existing.default != null &&
                    table.uniques.any { it.valid && it.columns == listOf(IDENTIFIER) }
            identifier = if (reusable) "present" else "add"
        }
        return ReportAdoption(identifier, version(kind, table, module))
    }

    private fun version(
        kind: DbKind,
        table: DbTable,
        module: String,
    ): String {
        if (kind == DbKind.POSTGRESQL) return "xmin"
        if (AdoptionMarks.addedVersion(table, module)) return "add"
        val maintained =
            table.column(VERSION)?.takeIf { it.maintained } ?: table.columns.find { it.maintained }
        return maintained?.let { "reuse:" + it.name } ?: "add"
    }

    // What the lists sort and filter by until the owner says otherwise: what a row is named by, the dates and amounts it always
    // has and when it was made; the references and the codes.
    private fun lists(
        report: ImportReport,
        entity: ReportEntity,
    ) {
        val required = (listOf(entity.root) + entity.requiredParts).flatMap { report.table(it)?.columns.orEmpty() }
        val all = required + entity.optionalParts.flatMap { report.table(it.table)?.columns.orEmpty() }
        val sort =
            required
                .filter { !it.nullable && it.use in SHOWN && it.property == entity.displayField && it.codes == null }
                .mapNotNull { it.property }
                .toMutableList()
        sort +=
            required
                .filter { !it.nullable && it.use in SHOWN && it.codes == null && it.timestamp == null && it.type in SORTED_BY_DEFAULT }
                .mapNotNull { it.property }
        if (required.any { !it.nullable && it.timestamp?.role == "createdAt" }) sort += "createdAt"
        entity.sortBy = sort
        entity.filterBy =
            all
                .filter { (it.use == "reference" && !unreachable(it, report.entities)) || (it.codes != null && it.use in SHOWN) }
                .mapNotNull { it.property }
    }

    // Whether [column] refers to a table of this module that no entity covers: the module has no property for it.
    private fun unreachable(
        column: ReportColumn,
        entities: List<ReportEntity>,
    ): Boolean = column.references?.let { to -> to.module == null && entities.none { to.table in it.allTables() } } == true

    /**
     * What a list is asked to be sorted or filtered by and cannot be: a reference to a table that no entity covers, for which
     * the module has no property. [leftOut] are the columns the report has left out for that.
     */
    fun listedWithoutEntity(
        report: ImportReport,
        leftOut: Set<Pair<String, String>> = emptySet(),
    ): List<String> {
        val covered = report.entities.flatMap { it.allTables() }.toSet()
        return report.usable().flatMap { entity ->
            val tables = entity.allTables()
            val without =
                tables
                    .flatMap { report.table(it)!!.columns }
                    .filter { column ->
                        column.use == REFERENCE && column.references?.let { it.module == null && it.table !in covered } == true
                    }.mapNotNull { it.property }
                    .toSet() + leftOut.filter { it.first in tables }.map { it.second }
            listOf("sortBy" to entity.sortBy, "filterBy" to entity.filterBy).flatMap { (list, names) ->
                names.orEmpty().filter { it in without }.map {
                    "${entity.name}: $list names $it, which refers to a table without an entity: take it out of $list, " +
                        "or give the table an entity"
                }
            }
        }
    }

    /**
     * What a list is asked to be sorted by and cannot be: a page starts after the value of the last record of the page
     * before, so every record needs one. The import says it as a problem, so that `--generate` does not refuse what the
     * import took.
     */
    fun unsortable(report: ImportReport): List<String> =
        report.usable().flatMap { entity ->
            val optional = entity.optionalParts.map { it.table }.toSet()
            val columns =
                entity
                    .allTables()
                    .flatMap { table -> report.table(table)!!.columns.map { it to (table in optional) } }
                    .filter { it.first.use in SHOWN || it.first.use == REFERENCE }
            entity.sortBy.orEmpty().distinct().mapNotNull { name ->
                val (column, part) =
                    columns.firstOrNull { (column, _) ->
                        val stamp = column.timestamp?.takeIf { it.confirmed == true }
                        if (name == "createdAt" || name == "updatedAt") {
                            stamp?.role == name
                        } else {
                            stamp == null && column.property == name
                        }
                    } ?: return@mapNotNull null
                val sorted =
                    !part && !column.nullable && column.use != REFERENCE && column.codes == null && column.type in SORTABLE
                if (sorted) {
                    null
                } else {
                    "${entity.name}: sortBy names $name, which cannot be sorted by: a list is sorted by a text, a number, " +
                        "a date or a time that every record has (a column that may be empty gives no place among the pages), " +
                        "not by a code or a reference. Take it out of sortBy"
                }
            }
        }

    /**
     * The entity that a reference to [table] names; null where no entity of the module lies over it. Every table of a record
     * has the key of its root, so the entity is the one the table is a required part of, else the read-only one over the root
     * (every row), else the first over the root.
     */
    fun referred(
        entities: List<ReportEntity>,
        table: String,
    ): ReportEntity? {
        val root = entities.firstOrNull { table in it.allTables() }?.root ?: return null
        return entities.firstOrNull { table in it.requiredParts }
            ?: entities.filter { it.root == root }.sortedByDescending { it.rootOnly }.first()
    }

    private fun pickList(
        previous: List<String>?,
        auto: List<String>?,
        now: List<String>?,
    ): List<String>? = if (previous == null || previous == auto) now else previous

    fun displayField(
        report: ImportReport,
        entity: ReportEntity,
    ): String? {
        val columns =
            (listOf(entity.root) + entity.requiredParts)
                .flatMap { report.table(it)?.columns.orEmpty() }
                // A code (a few values to choose from, or three letters) tells one record from another badly.
                .filter { it.use == FIELD && it.type == "string" && it.codes == null && (it.length ?: Int.MAX_VALUE) > CODE_LENGTH }
        val named =
            columns.find { it.property == "name" || it.property == "title" }
                ?: columns.find { saysName(it.property!!) }
                // A long or an empty description names a record badly.
                ?: columns.find { !it.nullable && (it.length ?: Int.MAX_VALUE) <= SHORT_TEXT && describes(it.property!!) }
                ?: columns.find { ImportListColumns.isCode(it.property!!) }
                // Not a column that may be empty: a line with an empty remark could not be opened.
                ?: columns.find { !it.nullable }
        return named?.property
    }

    private fun saysName(property: String): Boolean = property.endsWith("Name") || property.startsWith("nome") || property.endsWith("Nome")

    private fun describes(property: String): Boolean =
        property == "label" || property.startsWith("descr") ||
            listOf("Desc", "Description", "Descricao", "Label").any(property::endsWith)

    @Suppress("CyclomaticComplexMethod") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    private fun describe(
        report: ImportReport,
        description: ImportDescription,
        modules: Set<String>,
    ) {
        description.tables.forEach { (key, table) ->
            val name = describedTable(report, key, modules) ?: return@forEach
            // As in `load add`: a name with the module goes before a plain one.
            if (name == key && "${report.module}.$key" in description.tables.keys) return@forEach
            val entry =
                report.table(name)
                    ?: throw ImportException("the description names the table \"$name\", which the schema does not have")
            table.columns.forEach { (columnName, column) ->
                val target =
                    entry.columns.find { it.column == columnName }
                        ?: throw ImportException(
                            "the description names the column \"$name.$columnName\", which is not there or whose table is skipped",
                        )
                target.property = column.property ?: target.property
                column.codes.forEach { (value, codeName) -> code(target, value).name = codeName }
            }
            table.partOf?.let { describePart(report, name, it) }
            report.entities
                .filter { it.ownTable() == name && (it.rootOnly || it.root == name || it.requiredParts.isNotEmpty()) }
                .forEach { entity ->
                    entity.name = table.entity ?: entity.name
                    entity.plural = table.plural ?: table.entity?.let(Naming::plural) ?: entity.plural
                }
        }
        report.entities.forEach { entity ->
            entity.displayField = displayField(report, entity)
            lists(report, entity)
        }
    }

    // A names file of `load add` writes <Module>.<table> where two modules have a table of one name. Null for another
    // module's entry, which is passed over whether or not this schema has its table; a module that has no report is a
    // mistake, and is said.
    private fun describedTable(
        report: ImportReport,
        key: String,
        modules: Set<String>,
    ): String? {
        if (report.table(key) != null || key.indexOf('.') <= 0) return key
        val module = key.substringBefore('.')
        if (module == report.module) return key.substringAfter('.')
        if (module in modules) return null
        throw ImportException(
            "the description names \"$key\": there is no table of that name, and no import/$module.import.json of a " +
                "module $module",
        )
    }

    private fun describePart(
        report: ImportReport,
        name: String,
        part: PartDescription,
    ) {
        val own = report.entities.find { !it.rootOnly && it.requiredParts.isNotEmpty() && it.requiredParts.last() == name }
        val root =
            own?.root
                ?: report.entities.find { entity -> entity.optionalParts.any { it.table == name } }?.root
                ?: throw ImportException("the description makes \"$name\" a part, but it does not share the key of another table")
        if (own != null) makeOptional(report, own, name)
        report.entities.flatMap { it.optionalParts }.filter { it.table == name }.forEach {
            it.chosenBy = part.chosenBy
            it.value = part.value
        }
    }

    // The table stops being required: the other entities of the record get it as an optional part, with the parts its
    // own entity had. Without another one, the entity over the root takes it, so that the table never belongs to none.
    private fun makeOptional(
        report: ImportReport,
        own: ReportEntity,
        name: String,
    ) {
        report.entities.remove(own)
        val targets = report.entities.filter { it.root == own.root && !it.rootOnly && name !in it.requiredParts }
        targets
            .ifEmpty { listOf(overTheRoot(report, own, name)) }
            .forEach { target ->
                (own.optionalParts.map { it.table } + name).filterNot { it in target.allTables() }.forEach { table ->
                    val part = own.optionalParts.find { it.table == table }
                    target.optionalParts += ReportPart(table, part?.chosenBy, part?.value)
                }
                target.optionalParts.sortBy { it.table }
            }
    }

    private fun overTheRoot(
        report: ImportReport,
        own: ReportEntity,
        name: String,
    ): ReportEntity {
        val whole =
            report.entities.find { it.root == own.root && it.rootOnly }
                ?: own.also {
                    it.requiredParts = it.requiredParts - name
                    report.entities.add(it)
                }
        whole.rootOnly = false
        whole.note = null
        return whole
    }

    // The code of a value in a column's list, added in its place when the list has none.
    private fun code(
        column: ReportColumn,
        value: String,
    ): ReportCode {
        val codes = column.codes ?: mutableListOf<ReportCode>().also { column.codes = it }
        return codes.find { it.value == value }
            ?: ReportCode(value).also {
                codes += it
                codes.sortBy { code -> code.value }
            }
    }

    /** The owner's value when they changed it (it differs from what Eolent proposed), else the value of now. */
    private fun <T> pick(
        previous: T,
        auto: T,
        now: T,
    ): T = if (previous == auto) now else previous

    private fun merge(
        previous: ImportReport,
        auto: ImportReport,
        now: ImportReport,
        input: PlanInput,
    ): ImportReport {
        if (previous.database != now.database || previous.schema != now.schema) {
            throw ImportException(
                "the report of the module is of another database or schema (${previous.database}, ${previous.schema}); " +
                    "use another --module or move the report away",
            )
        }

        now.compatibility.forEach { question ->
            // The owner's answer wins, also over a ready one, whose reason then goes.
            val answer = previous.compatibility.find { it.id == question.id }?.answer
            if (answer != null && answer != question.answer) {
                question.answer = answer
                question.why = null
            }
        }

        now.tables.forEach { table ->
            val was = previous.table(table.table) ?: return@forEach
            val generated =
                input.schema.tables
                    .find { it.name == table.table }
                    ?.columns
                    ?.filter { it.computed || it.identity }
                    ?.map { it.name }
                    .orEmpty()
                    .toSet()
            mergeTable(was, auto.table(table.table)!!, table, input.chosen, generated)
        }

        mergeEntities(previous, auto, now)
        return now
    }

    private fun automatic(reason: String?): Boolean = reason != null && AUTOMATIC_REASONS.any(reason::startsWith)

    @Suppress("ComplexCondition", "CyclomaticComplexMethod") // The rules as eolent-dotnet has them, in the same places.
    private fun mergeTable(
        was: ReportTable,
        proposed: ReportTable,
        table: ReportTable,
        chosen: Collection<String>?,
        generated: Set<String>,
    ) {
        // A table the owner skipped stays skipped; --tables chooses anew, and a reason of Eolent's own that no longer
        // holds goes away.
        if (chosen == null && was.decision == SKIP && table.decision == IMPORT && !automatic(was.reason)) {
            table.decision = SKIP
            table.reason = was.reason
        }

        // The owner may decline the column; what is there already is read from the database and its marks, not from the
        // old report.
        if (was.adoption?.version == "absent" && table.adoption?.version == "add") table.adoption!!.version = "absent"

        was.key?.shown?.let { table.key?.shown = it }

        // A table that is left out keeps what the owner answered, for when it is imported again.
        if (table.columns.isEmpty() && was.columns.isNotEmpty()) {
            table.columns = was.columns
            table.adoption = was.adoption
            return
        }

        table.columns.forEach { column ->
            val before = was.columns.find { it.column == column.column }
            val suggested = proposed.columns.find { it.column == column.column }
            if (before != null && suggested != null) {
                // A column that the database has in another form now: an answer about the old one is not forced on it, and
                // does not stop the import.
                val another =
                    before.databaseType != column.databaseType || before.nullable != column.nullable || before.default != column.default
                if (!another) refuse(table.table, before, suggested, was.key, column.column in generated)
                column.declaredReference = before.declaredReference
                mergeColumn(before, suggested, column, another)
            }
        }
    }

    // What the database decides: the key cannot be left out or be a field, and what it computes cannot be written.
    @Suppress("ComplexCondition", "ThrowsCount") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    private fun refuse(
        table: String,
        before: ReportColumn,
        suggested: ReportColumn,
        key: ReportKey?,
        generated: Boolean,
    ) {
        val column = "$table.${before.column}"
        val unsupported = before.use == SKIP && before.reason?.startsWith("the type ") == true
        if (suggested.use == KEY && before.use != KEY && (key == null || key.column == before.column) && !unsupported) {
            throw ImportException(
                "$column is the key of the table and cannot have use \"${before.use}\": set it back to \"key\", or leave the " +
                    "whole table out (decision: skip)",
            )
        }
        if (generated && suggested.use == READ_ONLY && before.use == FIELD) {
            throw ImportException(
                "$column is ${suggested.reason}, so it cannot be a writable field: set its use to \"readOnly\" or \"skip\"",
            )
        }
    }

    // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    @Suppress("ComplexCondition", "CyclomaticComplexMethod")
    private fun mergeColumn(
        before: ReportColumn,
        suggested: ReportColumn,
        column: ReportColumn,
        another: Boolean,
    ) {
        val retyped = before.type != suggested.type
        // What the owner may change: leaving a column out, and making a field read-only or writable.
        val editable = setOf(FIELD, READ_ONLY)
        val leftOut = before.use == SKIP && suggested.use != SKIP && !automatic(before.reason)
        val chosenUse = before.use != suggested.use && before.use in editable && suggested.use in editable
        if (leftOut || (chosenUse && !(another && suggested.use == READ_ONLY))) {
            column.use = before.use
            column.reason = before.reason
            column.property = before.property ?: column.property
            column.type = column.type ?: before.type
        } else {
            // The name of an entry that was no field before, or whose declaration the owner now refuses, is made anew.
            val refused = before.use == REFERENCE && suggested.use != REFERENCE && before.declaredReference?.answer == "no"
            val renew = before.property == null || refused
            column.property = column.property?.let { if (renew) it else pick(before.property, suggested.property, it) }
        }

        before.codes
            .orEmpty()
            .filter { it.name != null && !retyped }
            .forEach { code(column, it.value).name = it.name }

        val proposed = column.timestamp
        val answered = before.timestamp
        if (proposed != null && answered != null) {
            proposed.role = answered.role
            proposed.confirmed = answered.confirmed
        } else if (answered?.confirmed == true && !retyped) {
            column.timestamp = answered
        }

        before.required?.takeIf { it.answer != null }?.let { answer ->
            val required = column.required ?: ReportRequired(needed = false).also { column.required = it }
            required.answer = answer.answer
            required.value = answer.value
        }
    }

    private fun same(
        first: ReportEntity,
        second: ReportEntity,
    ): Boolean = first.rootOnly == second.rootOnly && first.root == second.root && first.requiredParts == second.requiredParts

    private fun shapeOf(entities: List<ReportEntity>): List<String> =
        entities
            .map { entity ->
                "${entity.root}:${entity.requiredParts.joinToString(",")}:" +
                    "${entity.optionalParts.joinToString(",") { it.table }}:${entity.rootOnly}"
            }.sorted()

    // A list that the owner keeps, with those of the arrived references that the proposal of now lists.
    private fun withArrived(
        kept: List<String>?,
        described: List<String>?,
        arrived: List<String>,
    ): List<String>? = kept?.let { list -> list + arrived.filter { described?.contains(it) == true && it !in list } }

    // The references that this run brings: their table was not imported, or the column was no reference. A list that
    // the owner keeps could not name them before, and a screen shows the records of another only where the list takes
    // every reference.
    private fun arrived(
        previous: ImportReport,
        now: ImportReport,
        entity: ReportEntity,
    ): List<String> =
        entity.allTables().flatMap { table ->
            now.table(table)?.columns.orEmpty().mapNotNull { column ->
                val reference = column.references
                if (column.use != "reference" || reference == null || reference.module != null) return@mapNotNull null
                val before = previous.table(table)?.columns?.find { it.column == column.column }
                val held = before?.use == "reference" && previous.table(reference.table)?.decision == IMPORT
                // A table that the owner keeps without an entity has none still: the list could not name it.
                val nameable =
                    previous.table(reference.table)?.decision != IMPORT ||
                        previous.entities.any { reference.table in it.allTables() }
                column.property.takeIf { !held && nameable }
            }
        }

    private fun mergeEntities(
        previous: ImportReport,
        auto: ImportReport,
        now: ImportReport,
    ) {
        // The owner's list of entities stands. A table that is new to the report brings its proposal.
        var entities = previous.entities
        val known =
            previous.tables
                .filter { it.decision == IMPORT }
                .map { it.table }
                .toSet()
        // Untouched grouping: what a description now says about it may replace it.
        if (shapeOf(entities) == shapeOf(auto.entities) && shapeOf(now.entities) != shapeOf(auto.entities)) {
            now.entities.forEach { entity ->
                entities.find { same(it, entity) }?.let {
                    entity.writing = it.writing
                    entity.delete = it.delete
                }
            }
            entities = now.entities
        }

        entities.forEach { entity ->
            val proposed = auto.entities.find { same(it, entity) }
            val described = now.entities.find { same(it, entity) }
            if (proposed != null && described != null) {
                entity.name = pick(entity.name, proposed.name, described.name)
                entity.plural = pick(entity.plural, proposed.plural, described.plural)
                entity.displayField = pick(entity.displayField, proposed.displayField, described.displayField)
                entity.sortBy = pickList(entity.sortBy, proposed.sortBy, described.sortBy)
                entity.filterBy = pickList(entity.filterBy, proposed.filterBy, described.filterBy)
                entity.filterBy = withArrived(entity.filterBy, described.filterBy, arrived(previous, now, entity))
                entity.optionalParts.forEach { part ->
                    val before = described.optionalParts.find { it.table == part.table }
                    part.chosenBy = part.chosenBy ?: before?.chosenBy
                    part.value = part.value ?: before?.value
                }
            }
        }

        entities.forEach { entity ->
            forget(previous, now, entity, auto.entities.find { same(it, entity) }?.displayField)
        }

        val added =
            now.entities.filter { entity ->
                entity.allTables().any { it !in known } && entities.none { same(it, entity) }
            }
        now.entities = (entities + added).toMutableList()
    }

    // The lists of an entity name properties: one whose column the database no longer has is taken out of them, or the
    // report could not be generated from.
    private fun forget(
        previous: ImportReport,
        now: ImportReport,
        entity: ReportEntity,
        display: String?,
    ) {
        // A table that is gone takes its entity out as a whole; its lists stay for when it is back.
        if (entity.allTables().any { now.table(it) == null }) return

        fun properties(report: ImportReport) =
            entity
                .allTables()
                .flatMap { report.table(it)?.columns.orEmpty() }
                .mapNotNull { it.property }
                .toSet()

        val gone = properties(previous) - properties(now)
        if (gone.isEmpty()) return
        entity.sortBy = entity.sortBy?.filter { it !in gone }
        entity.filterBy = entity.filterBy?.filter { it !in gone }
        entity.searchBy = entity.searchBy?.filter { it !in gone }
        entity.columns = entity.columns?.filter { it !in gone }
        if (entity.displayField in gone) entity.displayField = display
    }

    /** What follows from the answers: entities that lost a table, what stands against writing, the space, the grants and the risks. */
    private fun label(
        report: ImportReport,
        input: PlanInput,
    ) {
        report.labels =
            input.previous?.let { ImportLabels.merge(it, report, input.schema, input.description) }
                ?: ImportLabels.propose(report, input.schema, input.description)
    }

    private fun labelProblems(report: ImportReport): List<String> {
        val labels = report.labels ?: return emptyList()
        val said =
            labels.entities.flatMap { (name, label) -> listOf(name to label.one, name to label.many) } +
                labels.fields.map { (name, label) -> name to label }
        return said
            .filterNot { ImportLabels.isLabel(it.second) }
            .map { "labels, ${it.first}: a label is one line of at most 60 characters, without quotes, backslashes, braces, $ or < >" }
    }

    private fun finish(
        report: ImportReport,
        auto: ImportReport,
        input: PlanInput,
    ) {
        val schema = input.schema
        val problems = mutableListOf<String>()
        // Such an entity stays in the report, so that it comes back with its table, but nothing is generated for it.
        report.entities.forEach { entity ->
            val gone = entity.allTables().filter { report.table(it)?.decision != IMPORT }
            if (gone.isNotEmpty()) {
                problems += "the entity ${entity.name}$LEFT_OUT${gone.joinToString(", ")} is not imported"
            }
        }

        input.chosen?.firstOrNull { report.table(it) == null }?.let {
            throw ImportException("--tables names \"$it\", which the schema does not have")
        }

        report.tables.filter { it.decision == IMPORT }.forEach { table ->
            checkNames(report, schema.kind, table, schema.tables.first { it.name == table.table })
            table.rowsWithoutPart = null
        }

        report
            .usable()
            .groupBy { it.root }
            .filterValues { group -> group.any { it.rootOnly } }
            .keys
            .forEach { root ->
                // "No row without a part" counts every part of the database. With a part that is not imported, rows that have
                // only that one are in no entity over a part, so it is not said then: the screens keep the section of the entity
                // over the root for them.
                val count = schema.rowsWithoutPart[root] ?: return@forEach
                val parts = schema.sharedKeys.filter { it.parent == root }
                if (count > 0 || parts.all { report.table(it.child)?.decision == IMPORT }) report.table(root)!!.rowsWithoutPart = count
            }

        val unheld = DeclaredReferences.settle(report, input)
        ImportShownKeys.settle(report)
        // After the declared references: a column that holds one after a yes is labelled as a reference.
        label(report, input)

        problems += entityProblems(report)
        problems += labelProblems(report)
        problems += listedWithoutEntity(report, unheld)
        problems += unsortable(report)
        problems += keyCycles(report, auto, schema)
        problems += hiddenRows(report, schema)
        notes(report, schema)
        problems +=
            report.entities
                .groupBy { it.name.lowercase() }
                .values
                .filter { it.size > 1 }
                .map { "two entities are named ${it.first().name}; rename one" }
        problems += cycles(report, input)
        if (schema.kind == DbKind.MYSQL) problems += MySqlReport.problems(report, schema)

        problems += DeclaredReferences.about(report, schema.notes)
        report.problems = problems.distinct()
        report.space = space(report)
        report.grants = grants(report)
        report.risks = risks(report) + notOurs(report, schema) + MySqlReport.risks(report, schema) +
            DeclaredReferences.about(report, schema.unchecked) + rowSecurityRisk(report, schema)
    }

    // A column of the adoption's name that cannot be used stops the import: it never renames, changes or removes one.
    @Suppress("ComplexCondition", "ThrowsCount") // The rules as eolent-dotnet has them, so that a change of one is found in the same place.
    private fun checkNames(
        report: ImportReport,
        kind: DbKind,
        table: ReportTable,
        found: DbTable,
    ) {
        val identifier = found.column(IDENTIFIER)
        if (table.adoption?.identifier == "add" && identifier != null) {
            val ours = AdoptionMarks.addedIdentifier(kind, found, report.module)
            if (fieldType(kind, identifier) != "guid" || !ours) {
                val owner =
                    identifier.addedBy?.takeIf { it != report.module }?.let {
                        "the adoption of the module $it added it: import as that module"
                    } ?: "it has no mark of this adoption"
                throw ImportException(
                    "${table.table} has a column $IDENTIFIER that cannot be reused (a uuid with a default and a unique index " +
                        "of its own): $owner. The import does not rename, change or remove it (hub ADR 0018, decision 7)",
                )
            }
        }
        if (table.adoption?.identifier in setOf("add", "present") && identifier != null &&
            identifier.default == null && !identifier.nullable
        ) {
            throw ImportException(
                "${table.table} has a required column $IDENTIFIER without a default: the import does not reuse it " +
                    "(hub ADR 0018, decision 7)",
            )
        }
        val version = found.column(VERSION)
        if (version != null && !version.maintained) {
            throw ImportException(
                "${table.table} has a column $VERSION that the database does not maintain: the import does not rename or " +
                    "reuse it (hub ADR 0018, decision 7)",
            )
        }
    }

    private fun entityProblems(report: ImportReport): List<String> {
        val problems = mutableListOf<String>()
        report.usable().filter { it.writing.enabled }.forEach { entity ->
            problems += againstWriting(report, entity).map { "writing cannot be switched on for ${entity.name}: $it" }
        }
        report.usable().forEach { entity ->
            entity.optionalParts.filter { it.chosenBy == null || it.value == null }.forEach {
                problems += "${entity.name}: say which value of the root chooses the part ${it.table} (chosenBy, value)"
            }
            entity
                .allTables()
                .flatMap { report.table(it)!!.columns }
                .mapNotNull { it.property }
                .groupingBy { it }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { problems += "${entity.name}: two columns give the property $it; rename one" }
        }
        return problems
    }

    // An earlier module's table refers to one of this module: the two modules would depend on each other.
    private fun cycles(
        report: ImportReport,
        input: PlanInput,
    ): List<String> =
        input.earlier.mapNotNull { (name, earlier) ->
            val back =
                input.schema.tables
                    .find { it.name == name }
                    ?.foreignKeys
                    ?.firstOrNull { it.schema == input.schema.schema && report.table(it.table)?.decision == IMPORT }
            val forward =
                report.tables
                    .filter { it.decision == IMPORT }
                    .flatMap { it.columns }
                    .any { it.references?.module == earlier.module }
            back?.takeIf { forward }?.let {
                "$name (module ${earlier.module}) and ${it.table} refer to each other across the two modules: they must be in one module"
            }
        }

    private fun hiddenRows(
        report: ImportReport,
        schema: DbSchema,
    ): List<String> =
        schema.tables
            .filter { it.rowSecurity && report.table(it.name)!!.decision == IMPORT }
            .sortedBy { it.name }
            .map {
                "${it.name}: row-level security shows this database user only some of the rows, so the counts and codes may be " +
                    "incomplete. Import as a user that sees every row, or leave the table out (decision: skip)"
            }

    private fun rowSecurityRisk(
        report: ImportReport,
        schema: DbSchema,
    ): List<String> {
        val secured =
            schema.tables
                .filter { it.rowSecurity && report.table(it.name)!!.decision == IMPORT }
                .map { it.name }
                .sorted()
        if (secured.isEmpty()) return emptyList()
        return listOf(
            "Row-level security on ${secured.joinToString(", ")} limits the application's own database user too: eolent_app " +
                "sees and changes only the rows that the policies give it. Check the policies before the application runs.",
        )
    }

    // The note is Eolent's own question about a record over several tables, asked while it is open and only where a code of the
    // root suggests it.
    private fun notes(
        report: ImportReport,
        schema: DbSchema,
    ) {
        report.entities.filterNot { it.rootOnly }.forEach { entity ->
            val siblings = report.entities.filter { !it.rootOnly && it.root == entity.root && it.requiredParts.isNotEmpty() }
            entity.note =
                when {
                    entity.optionalParts.isNotEmpty() -> {
                        "confirm which value chooses each optional part"
                            .takeUnless { entity.optionalParts.all { it.chosenBy != null && it.value != null } }
                    }

                    entity.requiredParts.isNotEmpty() && siblings.size > 1 && siblings.all { it.optionalParts.isEmpty() } -> {
                        evidence(schema, entity.root, siblings.map { it.requiredParts.last() }, entity.requiredParts.last())
                            .takeIf(String::isNotEmpty)
                            ?.let {
                                "is another table of this record a part of this entity, chosen by a value of the root? Then move " +
                                    "it to optionalParts and remove its own entity ($it)"
                            }
                    }

                    else -> {
                        null
                    }
                }
        }
    }

    /**
     * What still stands against switching writing on for an entity (hub ADR 0018, decisions 14 and 15); the generator
     * refuses while there is anything.
     */
    fun againstWriting(
        report: ImportReport,
        entity: ReportEntity,
    ): List<String> {
        val against = mutableListOf<String>()
        if (entity.rootOnly) against += "an entity over the root alone is always read-only"
        if (entity.writing.otherApplicationKeepsOtherDataUpToDate != "no") {
            against +=
                "the other application must not keep other data up to date from these tables (otherApplicationKeepsOtherDataUpToDate: no)"
        }
        if (entity.writing.otherApplicationStoppedWriting !in setOf("yes", "no")) {
            against += "answer whether the other application has stopped writing these tables (otherApplicationStoppedWriting)"
        }
        keyProblem(report, report.table(entity.root)!!)?.let { against += "${entity.root}.$it" }
        entity.allTables().forEach { name ->
            val table = report.table(name)!!
            table.engine?.let {
                against += "$name is stored by $it, which has no transactions: the owner changes it to InnoDB first"
            }
            table.columns.filter { it.use != KEY && unanswered(it) }.forEach {
                against += "$name.${it.column} is required and has no answer that gives it a value"
            }
        }
        return against
    }

    // Why the key of a new record cannot be had; null when it can. A UUID is made by the application. Otherwise the database
    // gives it, and on MySQL only the value of AUTO_INCREMENT is told to the one who inserts.
    private fun keyProblem(
        report: ImportReport,
        table: ReportTable,
    ): String? {
        val key = table.key ?: return null
        return when {
            key.type == "guid" -> {
                null
            }

            report.database != DbKind.MYSQL.provider -> {
                (
                    "${key.column} is a key that the database does not give (no identity, sequence or default), so a new " +
                        "record cannot be created"
                ).takeUnless { key.generated }
            }

            else -> {
                (
                    "${key.column} is a key that the database does not give by AUTO_INCREMENT, the only value MySQL tells " +
                        "the one who inserts, so a new record cannot be created"
                ).takeUnless { key.generated && !key.fromDefault }
            }
        }
    }

    private fun unanswered(column: ReportColumn): Boolean {
        val required = column.required?.takeIf { it.needed } ?: return false
        return when (required.answer) {
            "timeOfCreate", "timeOfChange" -> false
            "fixed" -> required.value == null
            "request" -> column.use != FIELD && column.use != REFERENCE
            else -> true
        }
    }

    // Columns with the names of the adoption that it did not add: used as they are, and no rollback removes them.
    private fun notOurs(
        report: ImportReport,
        schema: DbSchema,
    ): List<String> =
        report.tables.filter { it.decision == IMPORT }.flatMap { table ->
            val found = schema.tables.first { it.name == table.table }
            listOfNotNull(
                usedAsItIs(table.table, IDENTIFIER).takeIf {
                    table.adoption!!.identifier == "present" &&
                        !AdoptionMarks.addedIdentifier(schema.kind, found, report.module)
                },
                usedAsItIs(table.table, VERSION).takeIf { table.adoption!!.version == "reuse:$VERSION" },
            )
        }

    private fun usedAsItIs(
        table: String,
        column: String,
    ) = "$table: $column is there already and the adoption of this module did not add it. It is used as it is, and the " +
        "rollback script does not touch it."

    private fun space(report: ImportReport): ReportSpace {
        val tables =
            report
                .usable()
                .map { it.root }
                .distinct()
                .sorted()
                .map { report.table(it)!! }
                .filter { it.adoption!!.identifier == "add" }
                .map { ReportSpaceTable(it.table, it.rows, it.bytes, it.bytes + it.rows * EXTRA_BYTES_PER_ROW) }
        val rest =
            if (report.database == DbKind.MYSQL.provider) {
                "(the binary log and the undo log come on top)"
            } else {
                "(the transaction log, and on SQL Server the rewrite of a rowversion step, come on top)"
            }
        return ReportSpace(
            "An estimate of the disk space the fill needs beyond what the tables use now $rest.",
            tables.sumOf { it.extraBytes },
            tables,
        )
    }

    private fun grants(report: ImportReport): List<String> {
        val mySql = report.database == DbKind.MYSQL.provider

        fun quote(name: String) = if (mySql) "`" + name.replace("`", "``") + "`" else "\"" + name.replace("\"", "\"\"") + "\""

        val user = if (mySql) "'eolent_app'@'%'" else "eolent_app"
        val grants =
            if (mySql) {
                // A MySQL schema is a database.
                mutableListOf("CREATE DATABASE IF NOT EXISTS eolent;", "GRANT ALL PRIVILEGES ON eolent.* TO $user;")
            } else {
                mutableListOf(
                    "CREATE SCHEMA IF NOT EXISTS eolent AUTHORIZATION $user;",
                    // The application's own tables are named without a schema: without this its first migration goes into
                    // the default one, where its user may create nothing.
                    "ALTER ROLE $user SET search_path = eolent;",
                    "GRANT USAGE ON SCHEMA ${quote(report.schema)} TO $user;",
                )
            }
        report.usable().flatMap { it.allTables() }.distinct().sorted().forEach { table ->
            val writers =
                report.usable().filter {
                    it.writing.enabled && againstWriting(report, it).isEmpty() && table in it.allTables()
                }
            val rights =
                when {
                    writers.isEmpty() -> "SELECT"
                    writers.any { it.delete } -> "SELECT, INSERT, UPDATE, DELETE"
                    else -> "SELECT, INSERT, UPDATE"
                }
            grants += "GRANT $rights ON ${quote(report.schema)}.${quote(table)} TO $user;"
            // A serial column of PostgreSQL takes its value from a sequence, which the one who inserts must be allowed to use.
            sequence(report, table).takeIf { writers.isNotEmpty() }?.let { grants += "GRANT USAGE ON SEQUENCE $it TO $user;" }
        }
        return grants
    }

    // The sequence behind the key of a table, as `nextval` names it; null for an identity and outside PostgreSQL.
    private fun sequence(
        report: ImportReport,
        table: String,
    ): String? {
        val key = report.table(table)!!.columns.firstOrNull { it.use == KEY } ?: return null
        val name =
            key.default
                ?.let { NEXTVAL.find(it) }
                ?.groupValues
                ?.get(1) ?: return null
        return if ('.' in name) name else "\"${report.schema.replace("\"", "\"\"")}\".$name"
    }

    private fun risks(report: ImportReport): List<String> {
        val imported = report.tables.filter { it.decision == IMPORT }
        val risks =
            mutableListOf(
                "Adding a column changes someone else's table: back up first and run the script against a copy, with the other " +
                    "application's own tests, before the real database.",
                "The other application does not check the version: a form it opened before a change made here and saved after it " +
                    "overwrites that change without a word. One program should write a table at a time.",
                "Changes the other application makes are not in the audit log and are not published as events. Rules that only its " +
                    "code enforces are not in the schema and are not enforced here.",
                "The database lets anyone who may update a table change eolent_id, which breaks links to the record. Eolent adds " +
                    "no trigger against it; generated code never writes the column.",
                "A foreign key never appears as a key of the database in the API; a column that holds one to a table that is not " +
                    "imported is left out.",
            )
        risks +=
            if (report.database == DbKind.MYSQL.provider) {
                "MySQL keeps no version of a row by itself: the version is the column eolent_version, a time to the microsecond " +
                    "that the database sets whenever a value of the row changes. A statement that sets that column itself keeps " +
                    "the value it gives, and a change made that way can go unnoticed."
            } else {
                "The version is PostgreSQL's xmin: every update changes it, also one that changes nothing (a needless 412), and a " +
                    "dump and restore gives every row a new one."
            }
        if (imported.any { it.triggers != null }) {
            risks +=
                "These tables have triggers, which the fill fires: " +
                imported.filter { it.triggers != null }.joinToString(", ") { "${it.table} (${it.triggers!!.joinToString(", ")})" } + "."
        }
        // Said before writing is switched on; on PostgreSQL every key that the database gives can be read back.
        val unwritable =
            report
                .usable()
                .map { it.root }
                .distinct()
                .sorted()
                .filter { report.database == DbKind.MYSQL.provider && keyProblem(report, report.table(it)!!) != null }
        if (unwritable.isNotEmpty()) {
            risks +=
                "No entity over one of these tables can be written, only read, because its key is not a UUID and not " +
                "AUTO_INCREMENT: ${unwritable.joinToString(", ")}."
        }
        if (imported.any { it.checks != null }) {
            risks += "Check constraints are not translated into validation rules; the database refuses the value and the request fails."
        }
        if (report.django) {
            risks +=
                "Django: dumpdata and loaddata do not carry eolent_id, so rows loaded again get new identifiers; only a copy of " +
                "the database keeps them. Defaults in the models are not in the database: each required column needs an answer. " +
                "A form that was opened in the Django application before a change here, and is saved after it, writes its old " +
                "values over the change without a warning."
        }
        return risks
    }
}
