package com.eolentislabs.eolent.cli.db

import java.util.Locale

/** A column of a row class of the generated module. [type] is the Kotlin type of the row's property, without `?`. */
internal data class GenColumn(
    val source: ReportColumn,
    val member: String,
    val type: String,
    val nullable: Boolean,
)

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
) {
    val name: String get() = source.name

    val plural: String get() = source.plural

    val root: GenTable get() = parts.first().table

    /** Whether every table of the record has a version, so the record has one. */
    val versioned: Boolean get() = parts.all { it.table.versionColumn != null }

    val zoned: Boolean get() = (properties + listOfNotNull(created, updated)).any { it.column.source.zone != null }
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
    // Names of a property of eolent-dotnet's generated class that a column may not have; kept the same here.
    private val RESERVED = setOf("Key", "Id", "Version", "CreatedAt", "UpdatedAt", "Equals", "GetHashCode", "ToString", "GetType")
    private val MEMBER_RESERVED = setOf("key", "id", "version", "createdAt", "updatedAt", "rowVersion", "equals", "hashCode", "toString")

    /** What keeps a module from being generated, in the order of the report; empty when the report is answered. */
    fun open(report: ImportReport): List<String> {
        val open = report.problems.toMutableList()
        report.compatibility.filter { it.answer == null }.forEach {
            open += "compatibility.${it.id} (safe or breaks): ${it.question}"
        }
        val entities = report.usable()
        if (entities.isEmpty()) open += "no entity has all its tables imported"
        for (table in entities.flatMap { it.allTables() }.distinct().map { report.table(it)!! }) {
            table.columns.filter { it.timestamp != null && it.timestamp?.confirmed == null }.forEach { column ->
                val what = if (column.timestamp!!.role == "createdAt") "create" else "change"
                open += "${table.table}.${column.column}: is it the time of $what (timestamp.confirmed: true or false)?"
            }
        }
        return open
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
        val entities = report.usable()
        val wanted = entities.flatMap { it.allTables() }.distinct()
        // The key types first: a column that refers to a table of the module is read with that table's key type.
        val keys = wanted.associateWith { keyType(report.table(it)!!) }
        val tables = wanted.associateWith { table(report.table(it)!!, report.module, keys) }
        val built = entities.map { entity(it, entities, tables, report.schema) }
        return GenModule(report, tables.values.sortedBy { it.rowClass }, built)
    }

    private fun keyType(table: ReportTable): String =
        kotlinType(table.key?.type ?: throw ImportException("${table.table}: the report names no key"), zone = null)

    private fun table(
        table: ReportTable,
        module: String,
        keys: Map<String, String>,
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
        val columns =
            table.columns
                .filter { it.use in setOf("field", "readOnly", "reference") || it.column == reused }
                .map { column(it, keys) }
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
        return GenTable(table, module + rowClass, key.column, keys.getValue(table.table), identifier, columns, version)
    }

    private fun column(
        column: ReportColumn,
        keys: Map<String, String>,
    ): GenColumn {
        val reference = column.use == "reference"
        val type =
            if (reference) {
                column.references?.takeIf { it.module == null }?.let { keys[it.table] } ?: ofDatabase(column.databaseType)
            } else {
                kotlinType(column.type ?: "datetime", column.zone)
            }
        var member = column.property?.replaceFirstChar { it.lowercase(Locale.ROOT) } ?: "stamp"
        if (reference) {
            // The column holds the key of another record.
            member = member.removeSuffix("Id") + "Key"
        } else if (member in MEMBER_RESERVED) {
            member = "source" + pascal(member)
        }
        return GenColumn(column, member, type, column.nullable)
    }

    private fun entity(
        entity: ReportEntity,
        all: List<ReportEntity>,
        tables: Map<String, GenTable>,
        schema: String,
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
            for (column in part.table.columns.filter { it.source.property != null }) {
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
        return GenEntity(entity, schema, parts, properties, references, created, updated, display)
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
