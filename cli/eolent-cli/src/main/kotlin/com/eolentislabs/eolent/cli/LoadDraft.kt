package com.eolentislabs.eolent.cli

import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.util.Locale

/** An entity the load can write: what its definition says a create takes, and what its use case can do. */
internal data class LoadEntity(
    val module: ModuleNames,
    /** The name of the module in module.json, which is what a writer gives. */
    val manifest: String,
    val name: String,
    val plural: String,
    val fields: List<LoadField>,
    val validates: Boolean,
    val updates: Boolean,
    val deletes: Boolean,
    /** For the lines of a record (hub spec/lines.md): the name of that record's entity; else null. */
    val lineOf: String? = null,
    /** The totals that the record computes from its lines. */
    val totals: List<String> = emptyList(),
) {
    val full: String get() = "${module.pascal}.$name"
}

/** One field of a create: [type] is the definition's, [required] is false for a field with a default. */
internal data class LoadField(
    val name: String,
    val type: String,
    val required: Boolean,
    val defaulted: Boolean,
    val reference: String?,
    /** The values a field of fixed values takes; empty for any other field. */
    val values: List<String> = emptyList(),
)

/** An entity that has a definition the load cannot use. */
internal data class Unreadable(
    val module: String,
    val entity: String,
    val reason: String,
)

internal data class LoadDraft(
    val mapping: String,
    val writers: List<LoadEntity>,
    val gaps: List<String>,
)

/** A table of the description of the old database, as `eolent db import` writes it in its report. */
internal data class OldTable(
    val name: String,
    val imported: Boolean,
    val reason: String?,
    val key: String?,
    val columns: List<OldColumn>,
)

internal data class OldColumn(
    val name: String,
    val use: String?,
    val property: String?,
    val references: String?,
    /** The module that imported the referred table, where it is another one. */
    val referencedModule: String?,
    /** The portable type of the report; null when only names are known. */
    val type: String?,
    /** Value to name; a code without a name has null. */
    val codes: List<Pair<String, String?>>,
)

internal data class OldEntity(
    val name: String,
    val root: String,
    val hasParts: Boolean,
)

internal data class OldDatabase(
    val module: String,
    val schema: String,
    val entities: List<OldEntity>,
    val tables: List<OldTable>,
) {
    companion object {
        /** A report of `eolent db import` (import/<Module>.import.json), the same format on both stacks. */
        fun ofReport(json: JsonNode): OldDatabase =
            OldDatabase(
                text(json, "module") ?: "",
                text(json, "schema") ?: "",
                all(json["entities"]).map { entity ->
                    OldEntity(
                        requireNotNull(text(entity, "name")) { "an entity without a name" },
                        requireNotNull(text(entity, "root")) { "an entity without a root table" },
                        all(entity["requiredParts"]).isNotEmpty() || all(entity["optionalParts"]).isNotEmpty(),
                    )
                },
                all(json["tables"]).map(::table),
            )

        /** What a proposed names file says where a person decides; left as it is, it says nothing. */
        const val UNKNOWN = "?"

        /**
         * A names file over a report: what it says of a table or a column goes before what the report reads. A key is a
         * table's name, or `<Module>.<table>` where the reports of two modules have a table of one name.
         */
        fun named(
            report: OldDatabase,
            names: JsonNode,
        ): OldDatabase {
            val described = names["tables"]?.properties().orEmpty().associate { it.key to it.value }
            val entities = report.entities.associateBy { it.root }.toMutableMap()
            val tables =
                report.tables.map { table ->
                    val about = described["${report.module}.${table.name}"] ?: described[table.name] ?: return@map table
                    text(about, "entity")?.let { name ->
                        entities[table.name] = entities[table.name]?.copy(name = name) ?: OldEntity(name, table.name, hasParts = false)
                    }
                    table.copy(
                        columns =
                            table.columns.map { column ->
                                val said = about["columns"]?.get(column.name) ?: return@map column
                                // A code left as "?" keeps the name that the report has for it, and its value.
                                val codes =
                                    said["codes"]?.properties().orEmpty().map { (value, name) ->
                                        val reported = column.codes.firstOrNull { it.first == value }?.second
                                        value to (name.asString().takeIf { it != UNKNOWN } ?: reported)
                                    }
                                column.copy(
                                    property = text(said, "property") ?: column.property,
                                    codes = codes.ifEmpty { column.codes },
                                )
                            },
                    )
                }
            return report.copy(entities = entities.values.toList(), tables = tables)
        }

        /** A description file alone (`--describe`) says names, not types or keys. */
        fun ofDescription(json: JsonNode): OldDatabase {
            val tables = requireNotNull(json["tables"]) { "it has no \"tables\"" }
            val own = tables.properties().filter { text(it.value, "partOf") == null }.sortedBy { it.key }
            return OldDatabase(
                "",
                "",
                own.map { (name, described) -> OldEntity(text(described, "entity") ?: pascal(name), name, hasParts = false) },
                own.map { (name, described) ->
                    OldTable(
                        name,
                        imported = true,
                        reason = null,
                        key = "id",
                        columns =
                            described["columns"]?.properties().orEmpty().map { (column, about) ->
                                OldColumn(
                                    column,
                                    use = null,
                                    property = text(about, "property"),
                                    references = null,
                                    referencedModule = null,
                                    type = null,
                                    codes =
                                        about["codes"]?.properties().orEmpty().map {
                                            it.key to it.value.asString().takeIf { name -> name != UNKNOWN }
                                        },
                                )
                            },
                    )
                },
            )
        }

        private fun table(json: JsonNode): OldTable =
            OldTable(
                requireNotNull(text(json, "table")) { "a table without a name" },
                text(json, "decision") == "import",
                text(json, "reason"),
                json["key"]?.takeUnless(JsonNode::isNull)?.let { text(it, "column") },
                all(json["columns"]).map { column ->
                    OldColumn(
                        requireNotNull(text(column, "column")) { "a column without a name" },
                        text(column, "use"),
                        text(column, "property"),
                        column["references"]?.takeUnless(JsonNode::isNull)?.let { text(it, "table") },
                        column["references"]?.takeUnless(JsonNode::isNull)?.let { text(it, "module") },
                        text(column, "type"),
                        all(column["codes"]).map { requireNotNull(text(it, "value")) { "a code without a value" } to text(it, "name") },
                    )
                },
            )

        private fun text(
            json: JsonNode,
            name: String,
        ): String? = json[name]?.takeUnless(JsonNode::isNull)?.asString()?.takeIf { it != UNKNOWN }

        private fun all(json: JsonNode?): List<JsonNode> = json?.let { node -> (0 until node.size()).map(node::get) }.orEmpty()

        private fun pascal(name: String): String =
            name.split('_', ' ', '-', '.').filter(String::isNotEmpty).joinToString("") { part ->
                part.replaceFirstChar { it.uppercase(Locale.ROOT) }
            }
    }
}

/** The mapping of a load (hub spec/load.md), filled in from the description and the application's entities. */
internal class LoadDrafting(
    private val source: String,
    private val app: List<LoadEntity>,
    private val unreadable: List<Unreadable>,
    private val namesOnly: Boolean,
) {
    private class Field(
        val field: LoadField,
        val rule: ObjectNode,
        val referred: String?,
        val column: String,
    )

    private class Entry(
        val target: LoadEntity,
        val table: String,
        val key: String,
        val fields: List<Field>,
    )

    private class Chosen(
        val database: OldDatabase,
        val table: OldTable,
        val target: LoadEntity,
    )

    private val nodes = JsonNodeFactory.instance
    private val secrets = sortedSetOf<String>()

    // Named whether or not a table of the description is theirs: such an entity must not be silently missing.
    private val gaps = unreadable.map { "${it.module}.${it.entity} is not loaded: ${it.reason}." }.toMutableList()

    // The module of a report and a table of the old database, and the entity it becomes: two reports may have a table of
    // one name.
    private val targets = HashMap<Pair<String, String>, LoadEntity>()
    private val chosen = ArrayList<Chosen>()

    fun draft(databases: List<OldDatabase>): LoadDraft {
        databases.forEach(::choose)
        val entries = chosen.mapNotNull(::entry)
        val later = HashMap<Entry, MutableList<String>>()
        val ordered = order(entries, later)
        gaps += totalNotes(ordered.map { it.target to it.table }, app)
        return LoadDraft(mapping(ordered, later), ordered.map { it.target }, gaps)
    }

    private fun choose(database: OldDatabase) {
        for (entity in database.entities) {
            val table = database.tables.firstOrNull { it.name == entity.root && it.imported } ?: continue
            val matches = app.filter { plain(it.name) == plain(entity.name) }
            val target = matches.firstOrNull { it.module.pascal == database.module } ?: matches.singleOrNull()
            if (target == null) {
                gaps += notMatched(table, entity, matches.isEmpty())
            } else {
                targets[database.module to table.name] = target
                chosen += Chosen(database, table, target)
                if (entity.hasParts) {
                    gaps +=
                        "${target.full}: the record lies over several tables; only ${table.name} is mapped. Add a \"join\" for the others."
                }
            }
        }
        gaps +=
            database.tables.filterNot { it.imported }.map { table ->
                "table ${table.name} is not loaded: the report skips it${table.reason?.let { " ($it)" }.orEmpty()}."
            }
    }

    private fun notMatched(
        table: OldTable,
        entity: OldEntity,
        none: Boolean,
    ): String {
        val known = unreadable.firstOrNull { plain(it.entity) == plain(entity.name) }
        return when {
            known != null -> "table ${table.name}: ${known.module}.${known.entity} cannot be loaded: ${known.reason}."
            none -> "table ${table.name}: the application has no entity ${entity.name} with a create; it is not loaded."
            else -> "table ${table.name}: more than one module has an entity ${entity.name}; it is not loaded."
        }
    }

    private fun entry(one: Chosen): Entry? {
        val table = one.table
        val target = one.target
        val from = if (one.database.schema in DEFAULT_SCHEMAS) table.name else "${one.database.schema}.${table.name}"
        val key = table.key
        if (key == null) {
            gaps += "table ${table.name}: it has no key, so ${target.full} is not loaded."
            return null
        }
        if (namesOnly) gaps += "table $from: the description names no key; \"$key\" is assumed."
        val taken = HashSet<String>()
        val fields = table.columns.mapNotNull { field(from, key, target, it, taken, one.database) }
        // A line without a position goes after the last one of its record: nothing to fill in.
        target.fields.filterNot { it.name in taken || (target.lineOf != null && it.name == POSITION) }.forEach {
            val why = if (it.required) " and the create requires it: give it a rule, or every row is rejected" else ""
            gaps += "${target.full}.${it.name} has no column$why."
        }
        if (fields.isEmpty()) {
            gaps += "table $from: no column matches a field, so ${target.full} is not loaded."
            return null
        }
        return Entry(target, from, key, fields)
    }

    private fun field(
        from: String,
        key: String,
        target: LoadEntity,
        column: OldColumn,
        taken: MutableSet<String>,
        database: OldDatabase,
    ): Field? {
        if (column.use == "secret") {
            secrets += "$from.${column.name}"
            gaps += "column $from.${column.name} is a secret: it is never read."
            return null
        }
        if (column.use in NOT_LOADED || column.name == key) return null
        val field = matching(target, column, taken)
        if (field == null) {
            gaps += "column $from.${column.name} is not loaded: ${target.full} has no field for it."
            return null
        }
        val rule = nodes.objectNode()
        val (referred, named) = referredBy(field, column, database)
        var full: String? = null
        if (referred != null) {
            val other = named
            if (other == null || chosen.all { it.target != other || it.table.key == null }) {
                gaps += "column $from.${column.name} refers to $referred, which is not loaded: ${target.full}.${field.name} is left out."
                return null
            }
            full = other.full
            rule.put("ref", full)
            rule.put("column", column.name)
        } else {
            rule.put("column", column.name)
            if (field.type == "string" && field.values.isNotEmpty() && column.type in CODED) {
                fixedValues(from, target, field, column, rule, gaps)
            } else {
                codes(from, column, rule)
            }
        }
        taken += field.name
        return Field(field, rule, full, column.name)
    }

    private fun matching(
        target: LoadEntity,
        column: OldColumn,
        taken: Set<String>,
    ): LoadField? {
        val names =
            listOfNotNull(
                column.property,
                column.name,
                column.name + "Id",
                column.name.takeIf { it.endsWith("_id", ignoreCase = true) }?.dropLast(ID_SUFFIX),
                column.property?.let { it + "Id" },
            ).filter(String::isNotEmpty).map(::plain)
        return names.firstNotNullOfOrNull { name -> target.fields.firstOrNull { plain(it.name) == name && it.name !in taken } }
    }

    // A column without a foreign key whose field refers to an entity that is loaded.
    // The table a column refers to and the entity it becomes. Without a reference in the report the name of the field
    // may say it: the table of this report before one of another.
    private fun referredBy(
        field: LoadField,
        column: OldColumn,
        database: OldDatabase,
    ): Pair<String?, LoadEntity?> {
        column.references?.let { return it to referredEntity(targets, database, column.referencedModule, it) }
        val guessed =
            field.reference?.let { reference ->
                chosen
                    .filter { plain(it.target.name) == plain(reference) }
                    .minByOrNull { if (it.database === database) 0 else 1 }
            }
        return guessed?.table?.name to guessed?.target
    }

    private fun codes(
        from: String,
        column: OldColumn,
        rule: ObjectNode,
    ) {
        if (column.codes.isEmpty()) return
        if (column.codes.all { it.second != null }) {
            val map = rule.putObject("map")
            column.codes.forEach { (value, name) -> map.put(value, name) }
        } else {
            gaps += "column $from.${column.name} holds codes without names: they are loaded as they are. Add a \"map\"."
        }
    }

    // Referred entities first. A reference that would close a circle, or to the entity itself, is set later.
    private fun order(
        entries: List<Entry>,
        later: MutableMap<Entry, MutableList<String>>,
    ): List<Entry> {
        val done = LinkedHashSet<Entry>()
        val open = HashSet<Entry>()

        fun visit(entry: Entry) {
            if (entry in done || !open.add(entry)) return
            for (field in entry.fields) {
                val other = entries.firstOrNull { it.target.full == field.referred } ?: continue
                if (other in open && other !in done) {
                    later.getOrPut(entry) { ArrayList() } += field.field.name
                } else {
                    visit(other)
                }
            }
            open -= entry
            done += entry
        }
        entries.forEach(::visit)
        return done.toList()
    }

    private fun mapping(
        ordered: List<Entry>,
        later: Map<Entry, List<String>>,
    ): String {
        val json =
            nodes
                .objectNode()
                .put("mappingVersion", "1")
                .put("source", source)
                .put("timeZone", "UTC")
        gaps += "timeZone: \"UTC\" is assumed; set the zone that the old system's times without a zone are in."
        if (secrets.isNotEmpty()) json.putArray("secretColumns").also { array -> secrets.forEach(array::add) }
        val entities = json.putArray("entities")
        val aliases = aliases(source, ordered.map { it.target to it.table })
        for ((index, entry) in ordered.withIndex()) {
            val node = entities.addObject().put("target", entry.target.full).put("from", entry.table)
            aliases[index]?.let { node.put("alias", it) }
            node.putArray("key").add(entry.key)
            val fields = node.putObject("fields")
            entry.fields.forEach { fields.set(it.field.name, it.rule) }
            later[entry]?.let { names -> node.putArray("later").also { array -> names.forEach(array::add) } }
        }
        val checks = ordered.flatMap(::checks)
        if (checks.isNotEmpty()) json.putArray("checks").also { array -> checks.forEach(array::add) }
        return MAPPER.writeValueAsString(json).replace("\r\n", "\n") + "\n"
    }

    private fun checks(entry: Entry): List<ObjectNode> {
        val count =
            nodes
                .objectNode()
                .put("id", "${entry.target.full} count")
                .put("kind", "count")
                .put("table", entry.table)
        count.putObject("target").put("entity", entry.target.full)
        val date = entry.fields.firstOrNull { it.field.type in DATES }
        return listOf(count) +
            entry.fields.filter { it.field.type == "decimal" }.flatMap { amount ->
                val id = "${entry.target.full} ${amount.field.name}"
                val byMonth =
                    date?.let {
                        sum("$id per month", entry, amount).also { node ->
                            node.put("by", "month(${it.column})")
                            (node["target"] as ObjectNode).put("by", it.field.name)
                        }
                    }
                listOfNotNull(sum(id, entry, amount), byMonth)
            }
    }

    private companion object {
        /** `_id`. */
        const val ID_SUFFIX = 3
        val DEFAULT_SCHEMAS = setOf("", "public", "dbo")
        val NOT_LOADED = setOf("skip", "key", "version")
        val DATES = setOf("date", "datetime")
        val MAPPER: JsonMapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()

        fun plain(name: String): String = name.filter(Char::isLetterOrDigit).uppercase(Locale.ROOT)

        fun sum(
            id: String,
            entry: Entry,
            amount: Field,
        ): ObjectNode {
            val node =
                JsonNodeFactory
                    .instance
                    .objectNode()
                    .put("id", id)
                    .put("kind", "sum")
                    .put("table", entry.table)
            node.putArray("columns").add(amount.column)
            node.putObject("target").put("entity", entry.target.full).put("field", amount.field.name)
            return node
        }
    }
}

private val WHOLE = setOf("int", "long")

/** The field of a line's load that says its place. */
internal const val POSITION = "position"

/** The old types whose values are codes of a field of fixed values: whole numbers, text, or not known. */
private val CODED = WHOLE + "string" + null

private const val FILL = "?"

// An old column of codes or of free text in a field that takes only some values: the "map" is drafted with what
// is known, and "?" marks what a person says. A row with a value that is not mapped is rejected.
private fun fixedValues(
    from: String,
    target: LoadEntity,
    field: LoadField,
    column: OldColumn,
    rule: ObjectNode,
    gaps: MutableList<String>,
) {
    val where = "column $from.${column.name}"
    val into = "${target.full}.${field.name}"
    val takes = field.values.joinToString()
    val map = rule.putObject("map")
    if (column.codes.isNotEmpty()) {
        column.codes.forEach { (value, name) -> map.put(value, name ?: value.takeIf { it in field.values } ?: FILL) }
        val entries = map.properties().map { it.value.asString() }
        val refused = column.codes.mapNotNull { it.second }.filterNot { it in field.values }
        if (FILL in entries) {
            gaps += "$where holds codes and $into takes only $takes: fill in each \"$FILL\" of its \"map\" with one of these."
        }
        if (refused.isNotEmpty()) {
            gaps += "$where: its codes are named ${refused.joinToString()}, which $into does not take (it takes only " +
                "$takes): change them in its \"map\"."
        }
    } else if (column.type in WHOLE) {
        map.put(FILL, FILL)
        gaps += "$where holds numbers and $into takes only $takes: no codes were read, so replace the \"$FILL\" of its " +
            "\"map\" by an entry for each old value."
    } else {
        field.values.forEach { map.put(it, it) }
        gaps += "$where goes into $into, which takes only $takes, and no codes were read: its \"map\" passes these " +
            "values as they are; add every other old value to it."
    }
}

/**
 * The names file to fill in, in the form that `--describe` reads: the names as the tool reads them, and "?" where a
 * person decides. Null when every table has its entity.
 */
internal fun namesProposal(
    databases: List<OldDatabase>,
    app: List<LoadEntity>,
): String? {
    val nodes = JsonNodeFactory.instance
    val tables = nodes.objectNode()
    var open = false
    val roots =
        databases
            .flatMap { database ->
                database.entities.mapNotNull { entity ->
                    val table = database.tables.firstOrNull { it.name == entity.root && it.imported }
                    table?.let { Triple(database, entity, it) }
                }
            }.distinctBy { it.first.module to it.third.name }
    // Table names are unique in a schema only: a name that two modules import is written with its module, also where one
    // of the tables is not the root of an entity, since a plain name is of every table of that name.
    val shared =
        databases
            .flatMap { database -> database.tables.filter { it.imported }.map { it.name to database.module } }
            .distinct()
            .groupBy { it.first }
            .filterValues { it.size > 1 }
            .keys
    for ((database, entity, table) in roots) {
        val matches = app.filter { sameName(it.name, entity.name) }
        val target = matches.firstOrNull { it.module.pascal == database.module } ?: matches.singleOrNull()
        open = open || target == null
        val about = tables.putObject(if (table.name in shared) "${database.module}.${table.name}" else table.name)
        about.put("entity", target?.name ?: OldDatabase.UNKNOWN)
        about.put("readAs", entity.name)
        proposedColumns(about.putObject("columns"), table, target)
    }
    if (!open) return null
    val proposal = nodes.objectNode()
    val known = proposal.putObject("entitiesOfTheApplication")
    app.distinctBy { it.full }.forEach { entity ->
        val fields = known.putArray(entity.full)
        entity.fields.forEach { fields.add(it.name) }
    }
    proposal.set("tables", tables)
    return JsonMapper
        .builder()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .build()
        .writeValueAsString(proposal) + "\n"
}

/** What a names file says of no table and no column of the reports, each as a gap. */
internal fun unmatchedNames(
    databases: List<OldDatabase>,
    names: JsonNode,
): List<String> = names["tables"]?.properties().orEmpty().flatMap { (key, about) -> unmatched(databases, names, key, about) }

// The key is applied to these tables: a plain name is of each module's table of that name, unless the file names that
// one with its module.
private fun unmatched(
    databases: List<OldDatabase>,
    names: JsonNode,
    key: String,
    about: JsonNode,
): List<String> {
    val tables =
        databases.flatMap { database ->
            database.tables
                .filter {
                    val qualified = "${database.module}.${it.name}"
                    key == qualified || (key == it.name && names["tables"]?.get(qualified) == null)
                }.map { database.module to it }
        }
    if (tables.isEmpty()) {
        val known = databases.any { database -> database.tables.any { it.name == key } }
        return if (known) emptyList() else listOf("names file: the reports have no table $key, so what it says of it is not used.")
    }
    // A table that a report skips has no columns to speak of where another report imports it.
    val read = tables.filter { it.second.imported }.ifEmpty { tables }
    return read.flatMap { (module, table) ->
        val where = if (read.size > 1) "the report of $module" else "the reports"
        about["columns"]
            ?.properties()
            .orEmpty()
            .filterNot { said -> table.columns.any { it.name == said.key } }
            .map { "names file: the table $key has no column ${it.key} in $where, so it is not used." }
    }
}

private fun proposedColumns(
    columns: ObjectNode,
    table: OldTable,
    target: LoadEntity?,
) {
    table.columns
        .filterNot { it.use in NOT_NAMED || it.name == table.key }
        .forEach { column ->
            val field =
                target?.fields?.firstOrNull {
                    sameName(it.name, column.property ?: column.name) || sameName(it.name, column.name)
                }
            columns
                .putObject(column.name)
                .put("property", field?.name ?: OldDatabase.UNKNOWN)
                .put("readAs", column.property ?: column.name)
        }
}

// The entity that a referred table becomes. A reference names the module when another one imported the table; else the
// table is of this report, and only a table that the report does not list at all is looked for in the others, where one
// alone has it.
private fun referredEntity(
    targets: Map<Pair<String, String>, LoadEntity>,
    database: OldDatabase,
    module: String?,
    table: String,
): LoadEntity? =
    targets[(module ?: database.module) to table]
        ?: targets.entries
            .takeIf { module == null && database.tables.none { it.name == table } }
            ?.filter { it.key.second == table }
            ?.singleOrNull()
            ?.value

private fun sameName(
    one: String,
    other: String,
): Boolean = one.filter(Char::isLetterOrDigit).uppercase(Locale.ROOT) == other.filter(Char::isLetterOrDigit).uppercase(Locale.ROOT)

private val NOT_NAMED = setOf("secret", "skip", "key", "version")

// LegacyIds.MAX_PREFIX_LENGTH of eolent-kernel-load, which the command does not depend on.
private const val LEGACY_PREFIX_LENGTH = 35

// The legacy identifiers of an entry start with "<source>:<table>:", and the load refuses a start over 35 characters
// (spec/load.md section 9.1): a longer one gets a short alias, made from the name of the entity. Two entries of one entity
// get two names. The result is by the place of the entry.
private fun aliases(
    source: String,
    entries: List<Pair<LoadEntity, String>>,
): Map<Int, String> {
    val room = LEGACY_PREFIX_LENGTH - source.length - 2
    val taken = entries.filter { it.second.length <= room }.map { it.first.full to it.second }.toHashSet()
    return entries
        .withIndex()
        .filter { it.value.second.length > room }
        .associate { (index, entry) ->
            val name = entry.first.name.lowercase(Locale.ROOT)
            var alias = name.take(room)
            var number = 2
            while (!taken.add(entry.first.full to alias)) {
                alias = name.take(room - number.toString().length) + number
                number++
            }
            index to alias
        }
}

// A total of a record is computed from its lines by the module, so no rule writes an old one over it.
private fun totalNotes(
    entries: List<Pair<LoadEntity, String>>,
    app: List<LoadEntity>,
): List<String> =
    entries.map { it.first }.filter { it.lineOf != null }.flatMap { line ->
        val record = app.firstOrNull { it.module == line.module && it.name == line.lineOf }
        val table = entries.firstOrNull { it.first == record }?.let { " of ${it.second}" }.orEmpty()
        record?.totals.orEmpty().map {
            "${record?.full}.$it is computed from the lines (${line.full}): where the old data keeps a total of " +
                "its own, add a check of kind \"sum\" of that column$table with the target ${record?.full}, field $it, " +
                "to see where the two differ."
        }
    }
