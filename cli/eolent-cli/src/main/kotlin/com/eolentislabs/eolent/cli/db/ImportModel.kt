package com.eolentislabs.eolent.cli.db

import java.util.Locale

/** A column of a row class of the generated module. [type] is the Kotlin type of the row's property, without `?`. */
internal data class GenColumn(
    val source: ReportColumn,
    val member: String,
    val type: String,
    val nullable: Boolean,
    /** Of a table that is written: the database has a default, which a create that gives nothing leaves to it. */
    val defaulted: Boolean = false,
    /** What the generated code writes here on its own: `fixed`, `timeOfCreate`, `timeOfChange` or null. */
    val written: String? = null,
    /** The key of the table, shown as a number because people use it (`key.shown`). */
    val number: Boolean = false,
) {
    /**
     * The number of a 64-bit key: the API gives it as a string of its digits, because a browser cannot hold every such
     * number. The server still compares and orders it as a number.
     */
    val asText: Boolean get() = number && type == "Long"

    /** Whether the row's property may hold nothing. */
    val optionalInRow: Boolean get() = nullable || defaulted
}

/** A table of the generated module: the row class that maps it. A table may belong to several entities, the class is one. */
internal data class GenTable(
    val source: ReportTable,
    val rowClass: String,
    val keyColumn: String,
    val keyType: String,
    /** The row's property that holds the identifier of the API: `id` (`eolent_id`), `key` (a UUID key), or none (a part). */
    val identifierMember: String?,
    val columns: List<GenColumn>,
    /** The database column of the row's version; null when the owner declined a version. */
    val versionColumn: String?,
    /** Whether an entity of the module writes the table. */
    val writable: Boolean = false,
    /** Whether the database gives the key of a new row of the table: it is the root of an entity that is written. */
    val keyGenerated: Boolean = false,
) {
    val identifierIsKey: Boolean get() = identifierMember == "key"
}

/** A table of an entity and the name of its range variable in the entity's query. */
internal data class GenPart(
    val table: GenTable,
    val alias: String,
    val optional: Boolean,
)

/** One property of an entity's answer: [name] is its name in the API, [type] its Kotlin type without `?`. */
internal data class GenProperty(
    val name: String,
    val type: String,
    val nullable: Boolean,
    /** Left out of the answer when null: a property of an optional part. */
    val omit: Boolean,
    val part: GenPart,
    val column: GenColumn,
)

/**
 * A reference to a record: its API identifier is read with the record (same module, [target]) or asked of the other
 * module's contracts (an earlier one, [module]).
 */
internal data class GenReference(
    val property: GenProperty,
    val alias: String,
    val target: GenTable?,
    val module: String?,
    val entity: String,
)

/**
 * A property a list is sorted or filtered by, `createdAt` and `updatedAt` among them; [reference] is set when its values are
 * identifiers of other records.
 */
internal data class GenListed(
    val wire: String,
    val property: GenProperty,
    val reference: GenReference?,
)

internal data class GenEntity(
    val source: ReportEntity,
    /** The schema of the entity's tables. */
    val schema: String,
    val parts: List<GenPart>,
    val properties: List<GenProperty>,
    val references: List<GenReference>,
    val created: GenProperty?,
    val updated: GenProperty?,
    val display: GenProperty?,
    /** What the list is sorted by besides `id`. */
    val sorts: List<GenListed> = emptyList(),
    /** What the list is filtered by besides `id`. */
    val filters: List<GenListed> = emptyList(),
    /** The columns of the list after the one that names the record, as the screens name them. */
    val columns: List<String> = emptyList(),
    /** The texts that `q` searches besides what names the record. */
    val searched: List<GenProperty> = emptyList(),
) {
    /** The key of the table where people use it as a number; else null. */
    val number: GenProperty? get() = properties.firstOrNull { it.column.number }

    /** Whether the API creates and changes the records. */
    val writable: Boolean get() = source.writing.enabled

    /** The report switched delete on for an entity that is written (hub ADR 0018, decisions 9 and 13). */
    val deletable: Boolean get() = writable && source.delete

    val name: String get() = source.name

    val plural: String get() = source.plural

    val root: GenTable get() = parts.first().table

    /** Whether every table of the record has a version, so the record has one. */
    val versioned: Boolean get() = parts.all { it.table.versionColumn != null }

    /** Whether the code needs the zone of the times that the database keeps without one. */
    val zoned: Boolean
        get() =
            (properties + listOfNotNull(created, updated)).any { it.column.source.zone != null } ||
                (writable && parts.any { part -> part.table.columns.any { it.written != null && it.type == "LocalDateTime" } })
}

/** What the generator writes a module from: an answered report. */
internal data class GenModule(
    val report: ImportReport,
    val tables: List<GenTable>,
    val entities: List<GenEntity>,
) {
    val name: String get() = report.module

    val otherModules: List<String>
        get() = entities.flatMap { entity -> entity.references.mapNotNull { it.module } }.distinct().sorted()

    val zoned: Boolean get() = entities.any { it.zoned }
}

/** A reference that the module has no property for, because no entity covers the table it names. */
internal data class UnreachableReference(
    val column: String,
    val table: String,
)

/**
 * Reads an answered report into the model of a module; [open] names what has to be answered before. The rules and the
 * names of the API are those of eolent-dotnet, so that one report gives the same API on both stacks.
 *
 * The rules in one place, as eolent-dotnet has them, so that a change of one is found in the same place.
 */
@Suppress("TooManyFunctions", "ThrowsCount", "CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
internal object ImportModel {
    private val SORTABLE_TYPES = setOf("String", "Int", "Long", "BigDecimal", "LocalDate", "Instant")
    private val CODE_TYPES = setOf("String", "Int", "Long")
    private val FILTER_RESERVED = setOf("id", "searchText", "sortBy", "ascending")
    private val WRITTEN_BY_CODE = setOf("fixed", "timeOfCreate", "timeOfChange")

    // Names of a property of eolent-dotnet's generated class that a column may not have; kept the same here.
    private val RESERVED = setOf("Key", "Id", "Version", "CreatedAt", "UpdatedAt", "Equals", "GetHashCode", "ToString", "GetType")
    private val MEMBER_RESERVED = setOf("key", "id", "version", "createdAt", "updatedAt", "rowVersion", "equals", "hashCode", "toString")

    private val CODE_NAME = Regex("^[A-Z][A-Za-z0-9]*$")

    // Without an entity there is nothing to write; a table belongs to one module, so say which tables another one holds.
    private fun nothingToGenerate(report: ImportReport): String {
        fun of(
            start: String,
            say: (String, String) -> String,
        ) = report.tables
            .filter { it.decision == "skip" && it.reason.orEmpty().startsWith(start) }
            .groupBy({
                it.reason
                    .orEmpty()
                    .removePrefix(start)
                    .substringBefore(',')
            }, { it.table })
            .map { (module, tables) -> say(module, tables.joinToString(", ")) }

        val held = of("imported by the module ") { module, tables -> "the module $module already holds $tables" }
        // A table that another module only lists is in no entity there: importing into that module alone would change nothing.
        val listed =
            of("listed by the module ") { module, tables ->
                "the module $module lists $tables and holds them in no entity: give them an entity in the report of $module, " +
                    "or set their decision to skip there"
            }
        var why = "no entity has all its tables imported"
        if (held.isNotEmpty()) {
            why += ": ${held.joinToString("; ")}. A table belongs to one module: choose other tables here (--tables), " +
                "or import into that module (--module)"
        }
        return (listOf(why) + listed).joinToString(". ")
    }

    /** What keeps a module from being generated, in the order of the report; empty when the report is answered. */
    fun open(report: ImportReport): List<String> {
        val open = report.problems.filterNot(ImportPlanner::isLeftOut).toMutableList()
        report.compatibility.filter { it.answer == null }.forEach {
            open += "compatibility.${it.id} (safe or breaks): ${it.question}"
        }
        val entities = report.usable()
        if (entities.isEmpty()) open += nothingToGenerate(report)
        for (table in entities.flatMap { it.allTables() }.distinct().map { report.table(it)!! }) {
            table.columns.filter { it.timestamp != null && it.timestamp?.confirmed == null }.forEach { column ->
                val what = if (column.timestamp!!.role == "createdAt") "create" else "change"
                open += "${table.table}.${column.column}: is it the time of $what (timestamp.confirmed: true or false)?"
            }
        }
        // A name becomes a value of a field, in the API and in the screens: one PascalCase word
        // (spec/api-conventions.md, imported entities).
        for (table in entities.flatMap { it.allTables() }.distinct().map { report.table(it)!! }) {
            table.columns.filter { it.use != "skip" }.forEach { column ->
                column.codes.orEmpty().filter { it.name?.matches(CODE_NAME) == false }.forEach {
                    open +=
                        "${table.table}.${column.column}: the name of the code ${it.value} is \"${it.name}\", and a name is " +
                        "one PascalCase word, as SaoPaulo: correct the report"
                }
            }
        }
        // Delete is a write: it needs the answers that switching writing on asks for.
        entities.filter { it.delete && !it.writing.enabled }.forEach {
            open += "${it.name}: delete needs writing to be switched on (writing.enabled)"
        }
        for (entity in entities.filter { it.writing.enabled }) {
            ImportPlanner
                .againstWriting(report, entity)
                .map { "writing cannot be switched on for ${entity.name}: $it" }
                .filter { it !in open }
                .forEach { open += it }
            entity
                .allTables()
                .distinct()
                .map { report.table(it)!! }
                .forEach { open += notWritable(report, entity, it) }
        }
        return open
    }

    // What would make a generated create fail in the database.
    private fun notWritable(
        report: ImportReport,
        entity: ReportEntity,
        table: ReportTable,
    ): List<String> {
        val open = mutableListOf<String>()
        table.columns.filter { it.timestamp?.confirmed == true && it.required?.answer == "request" }.forEach {
            open +=
                "${table.table}.${it.column} is a time the API shows as createdAt or updatedAt, so no request gives it: answer " +
                "its required with timeOfCreate or timeOfChange"
        }
        table.columns.filter { it.use == "reference" && it.references?.module == null }.forEach { column ->
            val target = report.table(column.references!!.table)
            if (target?.decision != ImportReport.IMPORT) {
                open +=
                    "${table.table}.${column.column} refers to the table ${column.references!!.table}, which is not imported: " +
                    "import that table too, or set the column's use to skip"
            } else if (ofDatabase(column.databaseType) == "Int" && target.key?.type == "long") {
                open +=
                    "${table.table}.${column.column} is narrower than the key of ${target.table} that it refers to: set the " +
                    "column's use to skip, or leave writing of ${entity.name} off"
            }
        }
        return open.filter { it.isNotEmpty() }
    }

    /** References to a table that no entity covers: the module has no property for them, so each one is named. */
    fun unreachable(report: ImportReport): List<UnreachableReference> {
        val covered = report.entities.flatMap { it.allTables() }.toSet()
        return report.tables.filter { it.table in covered }.flatMap { table ->
            table.columns
                .filter { it.use == "reference" && it.references != null && it.references?.module == null }
                .filter { it.references!!.table !in covered }
                .map { UnreachableReference("${table.table}.${it.column}", it.references!!.table) }
        }
    }

    fun build(report: ImportReport): GenModule {
        ImportShownKeys.check(report)
        // The import says it as a problem; this is for a report that was edited after it.
        ImportPlanner.listedWithoutEntity(report).firstOrNull()?.let { throw ImportException(it) }
        val entities = report.usable()
        val wanted = entities.flatMap { it.allTables() }.distinct()
        // The key types first: a column that refers to a table of the module is read with that table's key type.
        val keys = wanted.associateWith { keyType(report.table(it)!!) }
        val writable = entities.filter { it.writing.enabled }
        val written = writable.flatMap { it.allTables() }.toSet()
        // A key that is a UUID is made by the application; any other comes from the database.
        val generated = writable.map { it.root }.filter { report.table(it)!!.key?.type != "guid" }.toSet()
        writable.flatMap { it.requiredParts + it.optionalParts.map { part -> part.table } }.firstOrNull { it in generated }?.let {
            throw ImportException("$it is the root of one entity that is written and a part of another: leave writing of one off")
        }
        val tables =
            wanted.associateWith { table(report.table(it)!!, report.module, keys, it in written, it in generated) }
        val built = entities.map { entity(it, entities, tables, report) }
        return GenModule(report, tables.values.sortedBy { it.rowClass }, built)
    }

    private fun keyType(table: ReportTable): String =
        kotlinType(table.key?.type ?: throw ImportException("${table.table}: the report names no key"), zone = null)

    private fun table(
        table: ReportTable,
        module: String,
        keys: Map<String, String>,
        written: Boolean,
        generated: Boolean,
    ): GenTable {
        val adoption = table.adoption ?: throw ImportException("${table.table}: the report has no adoption; import it again")
        val key = table.columns.firstOrNull { it.use == "key" } ?: throw ImportException("${table.table}: no column is the key")
        val identifier =
            when (adoption.identifier) {
                "key" -> "key"
                "none" -> null
                else -> "id"
            }
        val reused = adoption.version.removePrefix("reuse:").takeIf { adoption.version.startsWith("reuse:") }

        // A column the generated code writes on its own is mapped whatever the API does with it.
        fun own(column: ReportColumn): String? = column.required?.answer?.takeIf { written && column.use != "key" && it in WRITTEN_BY_CODE }
        val columns =
            table.columns
                .filter { it.use in setOf("field", "readOnly", "reference") || it.column == reused || own(it) != null }
                .map { column(it, keys, own(it), written) }
        columns.groupBy { it.member }.values.firstOrNull { it.size > 1 }?.let { twice ->
            throw ImportException(
                "${table.table}: the columns ${twice.joinToString(" and ") { it.source.column }} would both be named " +
                    "${twice.first().member}: give one another property name",
            )
        }
        val version =
            when {
                adoption.version == "absent" -> null
                adoption.version == "xmin" -> "xmin"
                adoption.version == "add" -> AdoptionMarks.VERSION
                else -> reused ?: throw ImportException("${table.table}: the version ${adoption.version} is not known")
            }
        val rowClass = pascalOfColumn(table.table) + "Row"
        return GenTable(table, module + rowClass, key.column, keys.getValue(table.table), identifier, columns, version, written, generated)
    }

    private fun column(
        column: ReportColumn,
        keys: Map<String, String>,
        written: String?,
        writable: Boolean,
    ): GenColumn {
        val reference = column.use == "reference"
        val type =
            if (reference) {
                column.references?.takeIf { it.module == null }?.let { keys[it.table] } ?: ofDatabase(column.databaseType)
            } else {
                column.type?.let { kotlinType(it, column.zone) }
                    ?: if (written == null) "Instant" else ofDatabaseValue(column.databaseType)
            }
        var member =
            column.property?.replaceFirstChar { it.lowercase(Locale.ROOT) }
                ?: if (written == null) "stamp" else Naming.camel(Naming.words(column.column))
        if (reference) {
            // The column holds the key of another record.
            member = member.removeSuffix("Id") + "Key"
        } else if (member in MEMBER_RESERVED) {
            member = "source" + pascal(member)
        }
        val defaulted = writable && written == null && column.default != null && column.use in setOf("field", "reference")
        return GenColumn(column, member, type, column.nullable, defaulted, written)
    }

    // The type of a column that the API does not show and the code writes: from the database's own name for it.
    private fun ofDatabaseValue(databaseType: String): String {
        val name = databaseType.substringBefore('(').substringBefore(' ')
        return when {
            databaseType == "tinyint(1)" || name in setOf("bool", "boolean", "bit") -> "Boolean"
            name == "date" -> "LocalDate"
            databaseType.contains("with time zone") || name == "timestamptz" -> "Instant"
            name in setOf("datetime", "timestamp") -> "LocalDateTime"
            name in setOf("numeric", "decimal") -> "BigDecimal"
            else -> ofDatabase(databaseType)
        }
    }

    private fun entity(
        entity: ReportEntity,
        all: List<ReportEntity>,
        tables: Map<String, GenTable>,
        report: ImportReport,
    ): GenEntity {
        val parts =
            listOf(GenPart(tables.getValue(entity.root), "r", false)) +
                entity.requiredParts.mapIndexed { i, t -> GenPart(tables.getValue(t), "p${i + 1}", false) } +
                entity.optionalParts.mapIndexed { i, t -> GenPart(tables.getValue(t.table), "o${i + 1}", true) }
        val properties = mutableListOf<GenProperty>()
        val references = mutableListOf<GenReference>()
        var created: GenProperty? = null
        var updated: GenProperty? = null
        for (part in parts) {
            // A value the application writes as it is configured is its own business: the API does not show it.
            val shown = part.table.columns.filter { it.source.property != null && !(entity.writing.enabled && it.written == "fixed") }
            for (column in shown) {
                val source = column.source
                val property = property(entity.name, part, column)
                if (source.timestamp?.confirmed == true) {
                    if (source.timestamp?.role == "createdAt") {
                        created = created ?: property
                    } else {
                        updated = updated ?: property
                    }
                    continue
                }
                if (source.use == "reference") {
                    val reference = reference(property, "f${references.size + 1}", all, tables) ?: continue
                    references += reference
                }
                properties += property
            }
        }
        number(entity, parts.first())?.let { properties.add(0, it) }
        properties.groupBy { it.name }.values.firstOrNull { it.size > 1 }?.let { twice ->
            throw ImportException(
                "${entity.name} would have two properties named ${twice.first().name}: give one of the columns another property name",
            )
        }
        val display =
            properties.firstOrNull {
                it.column.source.property == entity.displayField && it.type == "String" && !it.part.optional &&
                    it.column.source.codes == null
            }
                // A number that people use names the record unless the report chose another field, or the short id.
                ?: properties.firstOrNull {
                    it.column.number && (entity.displayField == null || entity.displayField == it.column.source.property)
                }
        val built = GenEntity(entity, report.schema, parts, properties, references, created, updated, display)
        return built.copy(
            sorts = sorts(report, built),
            filters = filters(report, built),
            columns = columns(report, built),
            searched = searched(report, built),
        )
    }

    // The key of the root table as a read-only property, where the owner says that people use it.
    private fun number(
        entity: ReportEntity,
        root: GenPart,
    ): GenProperty? {
        val key = root.table.source.key ?: return null
        val shown = key.shown?.takeIf { it.answer == "yes" } ?: return null
        val name = pascal(shown.property)
        if (name == entity.name || name in RESERVED) {
            throw ImportException("${root.table.source.table}: key.shown.property cannot be ${shown.property} for ${entity.name}")
        }
        val source =
            ReportColumn(
                column = key.column,
                databaseType = key.databaseType,
                use = "readOnly",
                property = shown.property,
                type = key.type,
            )
        val column = GenColumn(source, "key", root.table.keyType, nullable = false, number = true)
        return GenProperty(shown.property, kotlinType(key.type, zone = null), nullable = false, omit = false, part = root, column = column)
    }

    private fun searched(
        report: ImportReport,
        entity: GenEntity,
    ): List<GenProperty> =
        ImportSearch
            .columns(report, entity.source)
            .map { name ->
                entity.properties.firstOrNull {
                    it.column.source.property == name && it.type == "String" && it.column.type == "String" && it.column.source.codes == null
                } ?: throw ImportException(
                    "${entity.name}: searchBy names $name, which is not a text of it: q searches texts that are no codes",
                )
            }.filter { it != entity.display }

    // A column that is named and not shown (left out, a fixed value, a time that was not confirmed) is passed over.
    private fun columns(
        report: ImportReport,
        entity: GenEntity,
    ): List<String> {
        val source = entity.source

        fun property(name: String) = entity.properties.firstOrNull { it.column.source.property == name }
        val known =
            source
                .allTables()
                .flatMap { report.table(it)!!.columns }
                .mapNotNull { it.property }
                .toSet() + "createdAt"
        source.columns?.firstOrNull { it !in known && property(it) == null }?.let {
            throw ImportException("${entity.name}: columns names $it, which is not a property of it: correct the report")
        }
        return (source.columns ?: ImportListColumns.of(report, source))
            .distinct()
            .mapNotNull { if (it == "createdAt") it.takeIf { entity.created != null } else property(it)?.name }
            .filter { it != entity.display?.name }
    }

    private fun listed(
        entity: GenEntity,
        name: String,
        list: String,
    ): GenListed {
        val property =
            when (name) {
                "createdAt" -> entity.created
                "updatedAt" -> entity.updated
                else -> entity.properties.firstOrNull { it.column.source.property == name }
            }
                ?: throw ImportException("${entity.name}: $list names $name, which is not a property of it: correct the report")
        val stamp = name == "createdAt" || name == "updatedAt"
        return GenListed(if (stamp) name else property.name, property, entity.references.firstOrNull { it.property == property })
    }

    // A column that is named and not shown (left out, a fixed value, a time that was not confirmed) is passed over.
    private fun shown(
        report: ImportReport,
        entity: GenEntity,
        names: List<String>,
    ): List<String> {
        val known =
            entity.source
                .allTables()
                .flatMap { report.table(it)!!.columns }
                .mapNotNull { it.property }
                .toSet()
        return names.filter { name ->
            name == "createdAt" || name == "updatedAt" || name !in known ||
                entity.properties.any { it.column.source.property == name }
        }
    }

    private fun sorts(
        report: ImportReport,
        entity: GenEntity,
    ): List<GenListed> {
        val sorts =
            (shown(report, entity, entity.source.sortBy.orEmpty()) + always(entity))
                .distinct()
                .map { listed(entity, it, "sortBy") }
        sorts.firstOrNull { !sortable(it) }?.let {
            throw ImportException(
                "${entity.name}: sortBy names ${it.wire}, which cannot be sorted by: a list is sorted by a text, a number, a date " +
                    "or a time that every record has, not by a code or a reference",
            )
        }
        return sorts
    }

    // A shown number is sorted and filtered by without being asked for.
    private fun always(entity: GenEntity): List<String> =
        listOfNotNull(
            entity.number
                ?.column
                ?.source
                ?.property,
        )

    private fun sortable(listed: GenListed): Boolean {
        val property = listed.property
        return listed.reference == null && !property.nullable && !property.part.optional && property.column.source.codes == null &&
            property.type in SORTABLE_TYPES
    }

    private fun filters(
        report: ImportReport,
        entity: GenEntity,
    ): List<GenListed> {
        val filters =
            (shown(report, entity, entity.source.filterBy.orEmpty()) + always(entity))
                .distinct()
                .map { listed(entity, it, "filterBy") }
        filters
            .firstOrNull {
                it.wire in FILTER_RESERVED ||
                    (it.reference == null && it.property.column.source.codes != null && it.property.column.type !in CODE_TYPES)
            }?.let {
                throw ImportException(
                    "${entity.name}: filterBy names ${it.wire}, which cannot be filtered by: take it out, or give the column another " +
                        "property name",
                )
            }
        return filters
    }

    private fun property(
        entity: String,
        part: GenPart,
        column: GenColumn,
    ): GenProperty {
        val source = column.source
        val type =
            when {
                source.use == "reference" -> "UUID"
                source.codes != null -> "String"
                source.timestamp?.confirmed == true -> "Instant"
                source.type == "datetime" -> "Instant"
                else -> kotlinType(source.type!!, zone = null)
            }
        // Without a foreign key that the database enforces, a row may name a record that is gone.
        val dangling = source.use == "reference" && source.references?.enforced != true
        var name = pascal(source.property!!)
        if (name == entity || name in RESERVED) name += "Value"
        val wire = name.replaceFirstChar { it.lowercase(Locale.ROOT) }
        return GenProperty(wire, type, column.nullable || part.optional || dangling, part.optional, part, column)
    }

    // The record a reference column names; null when no entity covers its table.
    private fun reference(
        property: GenProperty,
        alias: String,
        all: List<ReportEntity>,
        tables: Map<String, GenTable>,
    ): GenReference? {
        val target = property.column.source.references!!
        target.module?.let { module ->
            val entity = target.entity ?: throw ImportException("the reference to ${target.table} names no entity of $module")
            return GenReference(property, alias, null, module, entity)
        }
        // Every table of a record has the root's key, so a reference to a part is one to the root.
        val root = all.firstOrNull { target.table in it.allTables() }?.root ?: return null
        // The entity the reference names: the one the referred table is a required part of, else the read-only one over
        // the root (every row), else the first over the root.
        val named =
            all.firstOrNull { target.table in it.requiredParts }
                ?: all.filter { it.root == root }.sortedByDescending { it.rootOnly }.first()
        return GenReference(property, alias, tables.getValue(root), null, named.name)
    }

    /** The class of a report type as a row holds it: a time without a zone is a local one. */
    private fun kotlinType(
        type: String,
        zone: String?,
    ): String =
        when (type) {
            "string" -> "String"
            "int" -> "Int"
            "long" -> "Long"
            "decimal" -> "BigDecimal"
            "bool" -> "Boolean"
            "date" -> "LocalDate"
            "datetime" -> if (zone == null) "Instant" else "LocalDateTime"
            "guid" -> "UUID"
            else -> throw ImportException("the report names the type $type, which the generator does not know")
        }

    /** The class of a key that a column of another module holds, from its database type. */
    fun ofDatabase(databaseType: String): String {
        val name = databaseType.substringBefore('(').substringBefore(' ')
        return when {
            name == "int" && databaseType.endsWith("unsigned") -> "Long"
            name in setOf("tinyint", "smallint", "mediumint", "int", "integer", "int2", "int4") -> "Int"
            name == "bigint" || name == "int8" -> "Long"
            name == "uuid" || databaseType == "binary(16)" -> "UUID"
            else -> "String"
        }
    }

    fun pascal(property: String): String = property.replaceFirstChar { it.uppercase(Locale.ROOT) }

    private fun pascalOfColumn(table: String): String = Naming.pascal(Naming.words(table))
}
