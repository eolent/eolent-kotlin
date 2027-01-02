package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import java.time.ZoneId
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.full.memberProperties
import kotlin.reflect.full.primaryConstructor

/**
 * A function that a field of a mapping names with `transform`, for what no rule of the mapping says; a load program
 * declares each as a bean. It is given the old value, and must give the same answer for it in every run.
 */
public class LoadTransform(
    public val name: String,
    public val apply: (Any?) -> Any?,
)

/** A mapping checked against the application: what each entry reads and writes, in the order in which they are loaded. */
internal class LoadPlan(
    val entries: List<PlanEntry>,
    val timeZone: ZoneId,
    val series: List<PlanSeries> = emptyList(),
    val history: List<PlanHistory> = emptyList(),
    val files: List<PlanFiles> = emptyList(),
) {
    /** Every table of the old database that the plan reads. */
    fun tables(): List<String> =
        (
            entries.flatMap { entry -> listOf(entry.mapping.from) + entry.mapping.joins.map { it.table } } +
                history.map { it.mapping.from } + files.map { it.mapping.from }
        ).distinct()

    companion object {
        private val SECRET_ENDINGS = listOf("password", "secret", "token", "apikey", "privatekey")

        private fun checkMerges(
            mapping: LoadMapping,
            entries: List<PlanEntry>,
            problems: MutableList<String>,
        ) {
            for (merge in mapping.merge) {
                val where = "merge of ${merge.entity}"
                val matched = entries.filter { it.entity == merge.entity }
                if (matched.isEmpty()) {
                    problems += "$where: no entry writes it"
                } else {
                    merge.by
                        .filter { by -> matched.none { entry -> entry.fields.any { it.name == by.field } } }
                        .forEach { problems += "$where: no entry maps \"${it.field}\"" }
                }
                if (mapping.merge.count { it.entity == merge.entity } > 1) problems += "$where: it has two rules"
            }
        }

        private fun checkChecks(
            mapping: LoadMapping,
            entries: List<PlanEntry>,
            holds: (KClass<*>, String) -> Boolean,
            problems: MutableList<String>,
        ) {
            for (check in mapping.checks) {
                val where = "check \"${check.id}\""
                val matched = entries.firstOrNull { it.entity == check.entity && it.mapping.from == check.table }
                if (matched == null) {
                    problems += "$where: no entry writes ${check.entity} from ${check.table}"
                    continue
                }
                val type = matched.writer.recordType
                listOfNotNull(check.field, check.targetBy)
                    .filter { !holds(type, it) }
                    .forEach { problems += "$where: ${type.simpleName} has no property for \"$it\"" }
                if ((check.by == null) != (check.targetBy == null)) {
                    problems += "$where: the groups are named on both sides, with \"by\" and \"target.by\", or on neither"
                }
                if (mapping.checks.count { it.id == check.id } > 1) problems += "$where: two checks have this name"
            }
        }

        fun isSecretName(name: String): Boolean {
            val plain = name.replace("_", "").replace("-", "")
            return SECRET_ENDINGS.any { plain.endsWith(it, ignoreCase = true) }
        }

        fun build(
            mapping: LoadMapping,
            writers: List<LoadWriter<*>>,
            transforms: List<LoadTransform>,
            modules: ModuleSet,
            seriesKeys: List<LoadSeries> = emptyList(),
            // The decimal places of the column that holds a property of a class of records; null when it has no fixed number.
            scaleOf: (KClass<*>, String) -> Int? = { _, _ -> null },
            // Whether a class of records has a property with this name.
            holds: (KClass<*>, String) -> Boolean = { type, name -> type.memberProperties.any { it.name == name } },
        ): LoadPlan {
            val problems = mutableListOf<String>()
            val zone =
                mapping.timeZone.takeIf { it == "UTC" || it in ZoneId.getAvailableZoneIds() }?.let(ZoneId::of)
            if (zone == null) problems += "the time zone \"${mapping.timeZone}\" is not known"
            val entries = mapping.entries.mapNotNull { planned(mapping, it, writers, modules, problems) }
            entries
                .groupBy { it.entity to it.mapping.name }
                .filterValues { it.size > 1 }
                .keys
                .forEach { (entity, name) -> problems += "$entity: two entries have the name \"$name\" in legacy identifiers" }
            entries.forEach { it.resolve(mapping, entries, transforms, scaleOf, problems) }
            checkChecks(mapping, entries, holds, problems)
            checkMerges(mapping, entries, problems)
            val series = PlanSeries.read(mapping, entries, seriesKeys, problems)
            val files = PlanFiles.build(mapping, entries, problems)
            val history = PlanHistory.build(mapping, entries, modules, problems)
            val ordered = if (problems.isEmpty()) ordered(entries, problems) else emptyList()
            if (problems.isNotEmpty()) throw LoadRefusedException(problems)
            return LoadPlan(ordered, checkNotNull(zone), series, history, files)
        }

        private fun planned(
            mapping: LoadMapping,
            entry: MappingEntry,
            writers: List<LoadWriter<*>>,
            modules: ModuleSet,
            problems: MutableList<String>,
        ): PlanEntry? {
            val where = "${entry.target} from ${entry.name}"
            val found = writers.filter { "${modules.find(it.module)?.pascalName}.${it.entity}" == entry.target }
            val writer = found.singleOrNull()
            if (writer == null) {
                problems += "$where: the load program has ${if (found.isEmpty()) "no" else "more than one"} writer for the entity"
                return null
            }
            val declared = modules.find(writer.module)?.entities?.firstOrNull { it.name == writer.entity }
            if (declared == null) {
                problems += "$where: no installed module declares the entity"
                return null
            }
            if (declared.tenancy != ManifestTenancy.TENANT_SCOPED) {
                problems += "$where: the entity is not tenant-scoped, and a load writes into one tenant only"
            }
            if ("${mapping.source}:${entry.name}:".length > LegacyIds.MAX_PREFIX_LENGTH) {
                problems +=
                    "$where: \"${mapping.source}:${entry.name}:\" is longer than ${LegacyIds.MAX_PREFIX_LENGTH} characters; " +
                    "give the entry a shorter alias"
            }
            if (entry.later.isNotEmpty() && writer.update == null) {
                problems += "$where: \"later\" fills fields after the record is written, so the writer needs an update"
            }
            return PlanEntry(entry, writer, entry.target)
        }

        // The target of every reference first; otherwise the order of the mapping.
        private fun ordered(
            entries: List<PlanEntry>,
            problems: MutableList<String>,
        ): List<PlanEntry> {
            val ordered = mutableListOf<PlanEntry>()
            val left = entries.toMutableList()
            while (left.isNotEmpty()) {
                val next = left.firstOrNull { entry -> entry.dependsOn.all { it in ordered } }
                if (next == null) {
                    problems += "the references of " + left.map { it.entity }.distinct().joinToString() + " form a cycle"
                    break
                }
                ordered += next
                left.remove(next)
            }
            return ordered
        }
    }
}

internal class PlanField(
    val name: String,
    /** The class of the value the request takes. */
    val type: KClass<*>,
    val rule: MappingRule,
    val columns: List<String>,
    val transform: LoadTransform?,
    val target: PlanEntry?,
    /** The decimal places the value is rounded to; null when it is not. */
    val scale: Int? = null,
)

internal class PlanEntry(
    val mapping: MappingEntry,
    val writer: LoadWriter<*>,
    val entity: String,
) {
    lateinit var read: LoadRead
        private set

    /** The position of each column name, as the mapping writes it, in a row. */
    val columns = LinkedHashMap<String, Int>()
    val fields = mutableListOf<PlanField>()

    /** Parameters of the request that no rule names and that must still be given, empty. */
    val empty = mutableListOf<String>()
    val dependsOn = LinkedHashSet<PlanEntry>()

    private val selected = mutableListOf<LoadColumn>()
    private val where = "$entity from ${mapping.name}"

    fun resolve(
        source: LoadMapping,
        entries: List<PlanEntry>,
        transforms: List<LoadTransform>,
        scaleOf: (KClass<*>, String) -> Int?,
        problems: MutableList<String>,
    ) {
        mapping.key.forEach { column(source, it, problems) }
        val keyLength = selected.size
        // Used in the query without being selected.
        mapping.joins
            .filter { secret(source, it.table, it.column) || secret(source, mapping.from, it.of) }
            .forEach { problems += "$where: the join of \"${it.table}\" uses a secret column" }
        mapping.where.forEach { column(source, it.column, problems) }
        val parameters = writer.request.primaryConstructor?.parameters
        if (parameters == null) {
            problems += "$where: ${writer.request.simpleName} has no primary constructor"
            return
        }
        val byName = parameters.associateBy { it.name }
        for ((name, rule) in mapping.fields.toSortedMap()) {
            val parameter = byName[name]
            if (parameter == null) {
                problems += "$where: field \"$name\" is not a field of the create request"
            } else {
                field(source, parameter, rule, entries, transforms, scaleOf, problems)
            }
        }
        for (parameter in parameters.filter { !it.isOptional && it.name !in mapping.fields }) {
            if (parameter.type.isMarkedNullable) {
                empty += checkNotNull(parameter.name)
            } else {
                problems += "$where: the create request needs the field \"${parameter.name}\", which no rule fills"
            }
        }
        read =
            LoadRead(mapping.from, mapping.query, mapping.joins, selected, keyLength) { column ->
                secret(source, mapping.from, column)
            }
    }

    private fun secret(
        source: LoadMapping,
        table: String,
        column: String,
    ): Boolean = LoadPlan.isSecretName(column) || "$table.$column" in source.secretColumns

    private fun column(
        source: LoadMapping,
        name: String,
        problems: MutableList<String>,
    ) {
        if (name in columns) return
        val dot = name.lastIndexOf('.')
        val table = if (dot < 0) mapping.from else name.substring(0, dot)
        val column = name.substring(dot + 1)
        val join = mapping.joins.indexOfFirst { it.table == table }.takeIf { table != mapping.from && it >= 0 }
        if (table != mapping.from && join == null) {
            problems += "$where: the column \"$name\" is of a table that the entry does not read"
            return
        }
        if (secret(source, table, column)) problems += "$where: the column \"$name\" is secret and is never read"
        // The same column written with and without its table is read once.
        val wanted = LoadColumn(join, column)
        val at = selected.indexOf(wanted).takeIf { it >= 0 } ?: selected.size.also { selected += wanted }
        columns[name] = at
    }

    // One check after the other, each with its own message.
    @Suppress("CyclomaticComplexMethod")
    private fun field(
        source: LoadMapping,
        parameter: KParameter,
        rule: MappingRule,
        entries: List<PlanEntry>,
        transforms: List<LoadTransform>,
        scaleOf: (KClass<*>, String) -> Int?,
        problems: MutableList<String>,
    ) {
        val name = checkNotNull(parameter.name)
        val field = "$where: field \"$name\""
        if (LoadPlan.isSecretName(name)) problems += "$field holds a secret and is not loaded"
        val type = parameter.type.classifier as? KClass<*>
        if (type == null || !LoadValues.isSupported(type)) problems += "$field has a type that a column cannot fill"
        if (rule.user != null) {
            if (source.users == null) {
                problems += "$field: \"user\" needs the \"users\" part of the mapping"
            } else if (type != UUID::class) {
                problems += "$field: \"user\" fills a field that holds an id"
            }
        }
        if (rule.default != null && (rule.ref != null || rule.user != null)) {
            problems += "$field: a reference or a user has no \"default\""
        }
        if (rule.round && (type == null || !LoadValues.isDecimal(type))) problems += "$field: \"round\" is for a decimal field"
        val scale = if (rule.round) scaleOf(writer.recordType, name) else null
        if (rule.round && scale == null) {
            problems +=
                "$field: \"round\" needs a column of ${writer.recordType.simpleName} with that name and a fixed number " +
                "of decimal places"
        }
        val transform = rule.transform?.let { wanted -> transforms.firstOrNull { it.name == wanted } }
        if (rule.transform != null && transform == null) problems += "$field: the load program has no transform \"${rule.transform}\""
        val of =
            rule.sum ?: rule.join ?: rule.first ?: rule.columns?.takeIf { rule.ref != null }
                ?: listOfNotNull(rule.column ?: rule.user)
        of.forEach { column(source, it, problems) }
        val target = rule.ref?.let { target(name, it, rule.table, of.size, entries, problems) }
        fields += PlanField(name, type ?: Any::class, rule, of, transform, target, scale)
    }

    private fun target(
        name: String,
        referenced: String,
        table: String?,
        columnCount: Int,
        entries: List<PlanEntry>,
        problems: MutableList<String>,
    ): PlanEntry? {
        val field = "$where: field \"$name\""
        val targets = entries.filter { it.entity == referenced && (table == null || table == it.mapping.alias || table == it.mapping.from) }
        val found = targets.singleOrNull()
        if (found == null) {
            problems +=
                if (targets.isEmpty()) {
                    "$field: the mapping has no entry of $referenced" + (table?.let { " from $it" } ?: "")
                } else {
                    "$field: $referenced has several entries, so \"table\" must name one"
                }
            return null
        }
        if (name !in mapping.later) dependsOn += found
        if (found.mapping.key.size != columnCount) {
            problems +=
                "$field: the key of $referenced from ${found.mapping.name} has ${found.mapping.key.size} columns, " +
                "the reference $columnCount"
        }
        return found
    }
}
