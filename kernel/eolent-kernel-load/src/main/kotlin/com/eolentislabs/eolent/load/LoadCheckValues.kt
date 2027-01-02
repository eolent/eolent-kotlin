package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.lines.RecordLine
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible

private const val VALUE_BATCH = 500

// The count of the rows that differ is in the comparison; this many of them are named, per entity.
private const val NAMED = 1000
private const val DIFFERS = "value-differs"
private val MAPPER = JsonMapper.builder().build()
private val NUMBERS = setOf(BigDecimal::class, Int::class, Long::class, Short::class, Double::class, Float::class)
private val MOMENTS = setOf(Instant::class, OffsetDateTime::class, ZonedDateTime::class)

/** One comparison of values: the id it has in the report, the old side and the new one. */
internal data class ValueSum(
    val check: String,
    val source: BigDecimal,
    val target: BigDecimal,
)

/** What was compared of the values of an entity, what was not, and the rows that differ. */
internal class ComparedValues(
    val fields: List<String>,
    val uncompared: List<String>,
    val sums: List<ValueSum>,
    val differing: List<LoadReportListed>,
)

/**
 * What is compared of the values of an entity that no check names (hub `spec/load.md` section 12.2): each old row against
 * its record, value by value, and what is kept in other tables by the number and the sums of its items. A value is read
 * from the old row as a run reads it, so what is compared is what the mapping says the record should hold.
 */
internal class LoadValueCheck(
    private val context: LoadContext,
    private val plan: LoadPlan,
    private val source: String,
    private val entity: String,
    private val entries: List<PlanEntry>,
) {
    private val writer = entries.first().writer
    private val properties = HashMap<KClass<*>, Map<String, KProperty1<out Any, *>>>()
    private val differing = mutableListOf<LoadReportListed>()

    // How one field of the request is found in the record.
    private class Comparison(
        val field: PlanField,
        val stored: (Any) -> Any?,
    ) {
        var compared = 0
        var same = 0
    }

    private class PartComparison(
        val part: LoadPart,
    ) {
        var oldItems = 0L
        var newItems = 0L
        val old = MutableList(part.numbers.size) { BigDecimal.ZERO }
        val now = MutableList(part.numbers.size) { BigDecimal.ZERO }
    }

    private val comparisons = mutableListOf<Comparison>()
    private val parts = mutableListOf<PartComparison>()

    fun compare(
        snapshot: LoadSnapshot,
        lines: List<LineRow>,
    ): ComparedValues {
        val uncompared = fields()
        val skipped = skipped(lines)
        val seen = HashSet<UUID>()
        for (entry in entries) {
            var batch = mutableListOf<PreparedRow>()
            rowsOf(snapshot, plan, source, entry, emptyMap(), null) { row, _ ->
                val id = row.legacyId.takeIf { row.rejection == null } ?: return@rowsOf
                if (id in skipped || !seen.add(LegacyIds.short(id))) return@rowsOf
                batch.add(row)
                if (batch.size == VALUE_BATCH) {
                    compare(batch)
                    batch = mutableListOf()
                }
            }
            if (batch.isNotEmpty()) compare(batch)
        }

        val sums =
            comparisons.map { ValueSum("values:$entity.${it.field.name}", it.compared.toBigDecimal(), it.same.toBigDecimal()) } +
                parts.flatMap { part ->
                    val id = "$entity.${part.part.field}"
                    listOf(ValueSum("rows:$id", part.oldItems.toBigDecimal(), part.newItems.toBigDecimal())) +
                        part.part.numbers.mapIndexed { i, number -> ValueSum("sum:$id.$number", part.old[i], part.now[i]) }
                }
        return ComparedValues(comparisons.map { it.field.name } + parts.map { it.part.field }, uncompared, sums, differing)
    }

    // What is compared of each field the entries fill, and the fields that cannot be.
    private fun fields(): List<String> {
        val uncompared = sortedSetOf<String>()
        for (field in entries.flatMap { it.fields }.distinctBy { it.name }) {
            val part = writer.parts.firstOrNull { it.field == field.name }
            // A user is matched by a file of the load, which a check does not read.
            val stored = if (field.rule.user == null) storedOf(field) else null
            when {
                part != null -> parts += PartComparison(part)
                stored != null -> comparisons += Comparison(field, stored)
                else -> uncompared += field.name
            }
        }
        return uncompared.toList()
    }

    // A merged row has the values of the survivor, a row without a record is counted by the comparison of the rows, and a
    // conflict is judged by its own line.
    private fun skipped(lines: List<LineRow>): Set<String> =
        context.store
            .mergedRows(entity)
            .map { it.legacyId }
            .toSet() +
            lines
                .filter { it.entity == entity }
                .filter {
                    it.kind == "rejected" || it.kind == "conflict" || (it.kind == "listed" && it.code !in LoadChecker.WITH_RECORD)
                }.map { it.legacyId }

    private fun compare(rows: List<PreparedRow>) {
        context.unitOfWork.run {
            val map = context.store.byKeys(entity, rows.map { checkNotNull(it.legacyKey) }).associate { it.legacyKey to it.newId }
            val records = context.records.live(writer.recordType, map.values)
            // What each reference of the old rows points to in the application.
            val targets = HashMap<Pair<String, String>, UUID>()
            rows
                .flatMap { it.references }
                .groupBy({ checkNotNull(it.first.target).entity }, { it.second })
                .forEach { (target, ids) ->
                    val asked = ids.distinct().associateBy(LegacyIds::sha256)
                    context.store.byKeys(target, asked.keys).forEach { targets[target to asked.getValue(it.legacyKey)] = it.newId }
                }
            val found =
                rows.mapNotNull { row ->
                    val id = map[row.legacyKey]
                    val record = id?.let(records::get)
                    if (record == null) null else Triple(row, id, record)
                }
            found.forEach { (row, _, record) -> values(row, record, targets) }
            parts.forEach { part -> items(part, found.map { it.first to it.second }) }
        }
    }

    private fun values(
        row: PreparedRow,
        record: Any,
        targets: Map<Pair<String, String>, UUID>,
    ) {
        val references = row.references.associate { (field, id) -> field.name to (checkNotNull(field.target).entity to id) }
        for (comparison in comparisons.filterNot { it.field.name in row.erased }) {
            val name = comparison.field.name
            val reference = references[name]
            // Nothing in the old row: what the module puts there is its own.
            var old = (if (reference != null) targets[reference] ?: UUID(0, 0) else row.values[name]) ?: continue
            if (old is String) old = writer.asStored[name]?.invoke(old) ?: old
            val now = comparison.stored(record)
            // A reference to a row that has no record is left empty by the run, which marks or rejects it.
            if (old != UUID(0, 0) || now != null) count(comparison, row, same(old, now))
        }
    }

    private fun count(
        comparison: Comparison,
        row: PreparedRow,
        same: Boolean,
    ) {
        comparison.compared++
        if (same) comparison.same++ else differs(row, comparison.field.name)
    }

    private fun items(
        part: PartComparison,
        found: List<Pair<PreparedRow, UUID>>,
    ) {
        val stored = part.part.read(found.map { it.second })
        for ((row, id) in found) {
            // Nothing in the old row: what the module keeps there is its own, as for a field.
            val old = listed(row.values[part.part.field] ?: continue)
            val now = stored[id].orEmpty()
            part.oldItems += old.size
            part.newItems += now.size
            var same = old.size == now.size
            part.part.numbers.forEachIndexed { i, number ->
                val before = old.fold(BigDecimal.ZERO) { sum, item -> sum + number(item.get(number)) }
                val after = now.fold(BigDecimal.ZERO) { sum, item -> sum + (item[number] ?: BigDecimal.ZERO) }
                part.old[i] += before
                part.now[i] += after
                if (before.compareTo(after) != 0) same = false
            }
            if (!same) differs(row, part.part.field)
        }
    }

    private fun differs(
        row: PreparedRow,
        field: String,
    ) {
        if (differing.size < NAMED) differing += LoadReportListed(entity, checkNotNull(row.legacyId), DIFFERS, field)
    }

    // The way a value of the request is read from the record; null where there is none, or the two cannot be compared.
    private fun storedOf(field: PlanField): ((Any) -> Any?)? {
        writer.stored[field.name]?.let { return it }
        val property = properties(writer.recordType)[field.name]
        if (property == null) {
            // A line holds the id of its record as `recordId`, whatever the request of its load calls it.
            val parent =
                writer.recordType.java
                    .getAnnotation(LinesOf::class.java)
                    ?.record
            val ofParent = parent != null && field.target?.writer?.recordType == parent
            return if (ofParent) { record -> (record as RecordLine).recordId } else null
        }
        val asked = kind(field.type)
        val held = kind(property.returnType.classifier as? KClass<*>)
        return if (asked != null && asked == held) { record -> property.getter.call(record) } else null
    }

    private fun properties(type: KClass<*>): Map<String, KProperty1<out Any, *>> =
        properties.getOrPut(type) { type.memberProperties.onEach { it.isAccessible = true }.associateBy { it.name } }
}

// The items of a list of the request: a JSON array, as text or as the value of a JSON column.
private fun listed(value: Any?): List<JsonNode> {
    val text = (value as? JsonField)?.text ?: value as? String ?: return emptyList()
    val node =
        try {
            MAPPER.readTree(text)
        } catch (
            @Suppress("SwallowedException") bad: JacksonException,
        ) {
            return emptyList()
        }
    return if (node.isArray) node.values().toList() else emptyList()
}

private fun number(node: JsonNode?): BigDecimal =
    when {
        node == null -> BigDecimal.ZERO
        node.isNumber -> node.decimalValue()
        node.isString -> node.asString().toBigDecimalOrNull() ?: BigDecimal.ZERO
        else -> BigDecimal.ZERO
    }

private fun kind(type: KClass<*>?): String? =
    when {
        type == null -> null
        type == String::class || type.java.isEnum -> "text"
        type == Boolean::class -> "bool"
        type == UUID::class -> "id"
        type in NUMBERS -> "number"
        type in MOMENTS -> "moment"
        type.java.name.startsWith("java.time.") -> type.java.name
        else -> null
    }

private fun same(
    old: Any,
    now: Any?,
): Boolean =
    when {
        now == null -> false
        old is Enum<*> || now is Enum<*> -> name(old).equals(name(now), ignoreCase = true)
        old is String && now is String -> old.trim() == now.trim()
        old is Number && now is Number -> BigDecimal(old.toString()).compareTo(BigDecimal(now.toString())) == 0
        else -> moment(old) == moment(now)
    }

private fun name(value: Any): String = (value as? Enum<*>)?.name ?: value.toString()

// The databases keep a moment to the microsecond.
private fun moment(value: Any): Any =
    when (value) {
        is Instant -> value.truncatedTo(ChronoUnit.MICROS)
        is OffsetDateTime -> value.toInstant().truncatedTo(ChronoUnit.MICROS)
        is ZonedDateTime -> value.toInstant().truncatedTo(ChronoUnit.MICROS)
        else -> value
    }
