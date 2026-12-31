package com.eolentislabs.eolent.load

import java.text.Normalizer
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeParseException
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * Fields of which only one record may hold a value, where no unique index of the database says it: a rule that the module
 * checks in its code. A plan reads it to say which rows a run will refuse.
 */
public class LoadUniqueRule(
    /** The fields, as a mapping names them; together they are one value. */
    public val fields: List<String>,
    /** The code the module refuses the second one with. */
    public val code: String,
    /** The form in which the module compares a value, such as a number without its spaces. */
    public val compare: (String) -> String = { it },
)

/** Old rows that hold one value of which only one record may. */
public data class LoadPlanRepeat(
    val entity: String,
    val code: String,
    val fields: List<String>,
    /** The rows, the one a run would load first; the value itself is never named. */
    val legacyIds: List<String>,
    /** Whether a record that is in the application already holds it: then none of the rows would be loaded. */
    val alreadyThere: Boolean,
)

// Who holds a value: a record that is there (its id), or an old row of this plan.
private class Holder(
    val record: UUID?,
    val legacyId: String?,
)

private class Rule(
    val declared: LoadUniqueRule,
    /** The class of each field's value; a field that is no property of the record is a text. */
    val types: List<Class<*>>,
    private val ignoreCase: List<Boolean>,
    private val ignoreAccents: List<Boolean>,
    private val ignoreTrailing: List<Boolean>,
) {
    val claimed = LinkedHashMap<String, MutableList<Holder>>()

    // Null when the form in which the module compares leaves nothing of a part: the field is empty then.
    fun key(parts: List<String>): String? {
        val compared =
            parts.mapIndexed { i, part ->
                var form = declared.compare(part)
                if (ignoreTrailing[i]) form = form.trimEnd(' ')
                if (ignoreAccents[i]) form = MARKS.replace(Normalizer.normalize(form, Normalizer.Form.NFD), "")
                if (ignoreCase[i]) form.uppercase(Locale.ROOT) else form
            }
        return if (compared.any { it.isEmpty() }) null else compared.joinToString("\u001f")
    }

    private companion object {
        val MARKS = Regex("\\p{Mn}+")
    }
}

/** The unique values of one entry: of the database's unique indexes and of the writer's rules. */
internal class PlanUnique private constructor(
    private val rules: List<Rule>,
    // The record that a load made already, by the short form of the legacy identifier: it holds its own value.
    private val mine: Map<UUID, UUID>,
) {
    /**
     * What the row would hold, per rule; null where a part is empty, which no unique rule counts. Read before the row is
     * bound, which changes its references.
     */
    fun values(
        row: PreparedRow,
        referred: (PlanField, String) -> Pair<UUID, UUID?>,
    ): List<String?> =
        rules.map { rule ->
            val parts =
                rule.declared.fields.mapIndexed { i, name ->
                    val reference = row.references.firstOrNull { it.first.name == name }
                    if (reference != null) {
                        val (old, record) = referred(reference.first, reference.second)
                        record?.toString() ?: "row $old"
                    } else {
                        row.values[name]?.let { canonical(it, rule.types[i]) }.orEmpty()
                    }
                }
            if (parts.any { it.isEmpty() }) null else rule.key(parts)
        }

    /** Whether another holds one of the values of the row: what [claim] would refuse, without taking anything. */
    fun taken(
        values: List<String?>,
        legacyId: String,
    ): Boolean = heldByAnother(values, mine[LegacyIds.short(legacyId)]).isNotEmpty()

    private fun heldByAnother(
        values: List<String?>,
        own: UUID?,
    ): List<Pair<Rule, MutableList<Holder>>> =
        rules.zip(values).mapNotNull { (rule, value) ->
            val holders = value?.let(rule.claimed::get)
            holders?.takeIf { all -> all.any { it.record == null || it.record != own } }?.let { rule to it }
        }

    /**
     * Takes the values of the row for it, or says which rule has given one of them away: its code and fields. A refused
     * row is noted under every rule that has given its value away, and takes no other value.
     */
    fun claim(
        values: List<String?>,
        legacyId: String,
    ): Pair<String, String>? {
        val own = mine[LegacyIds.short(legacyId)]
        val taken = heldByAnother(values, own)
        taken.forEach { (_, holders) -> holders += Holder(own, legacyId) }
        taken.firstOrNull()?.let { (rule, _) -> return rule.declared.code to rule.declared.fields.joinToString("+") }
        rules.zip(values).forEach { (rule, value) ->
            if (value != null) rule.claimed.getOrPut(value) { mutableListOf() } += Holder(own, legacyId)
        }
        return null
    }

    fun repeats(entity: String): List<LoadPlanRepeat> {
        // A record stands for more than one old row where rows were merged into it.
        val oldOf = mine.entries.groupBy({ it.value }, { it.key })
        return rules.flatMap { rule ->
            rule.claimed.values.mapNotNull { holders ->
                // The row whose record holds it comes first, as it is the one that stays.
                val rows = holders.filter { it.legacyId != null }.sortedBy { it.record == null }.map { it.legacyId!! }
                // A record that the application holds and that is not one of these rows.
                val already =
                    holders.any { holder ->
                        holder.legacyId == null && oldOf[holder.record].orEmpty().let { old -> rows.none { LegacyIds.short(it) in old } }
                    }
                if (rows.size > 1 || (rows.size == 1 && already)) {
                    LoadPlanRepeat(entity, rule.declared.code, rule.declared.fields, rows, already)
                } else {
                    null
                }
            }
        }
    }

    companion object {
        /** Call it inside a unit of work of the tenant. */
        fun read(
            records: LoadRecords,
            entry: PlanEntry,
            mine: Map<UUID, UUID>,
        ): PlanUnique {
            val type = entry.writer.recordType
            val fields = entry.fields.map { it.name }.toSet()
            val table = records.uniques(type)
            val without = setOf("tenantId")
            val indexes =
                table.indexes.mapNotNull { index ->
                    val named = index.properties.filterNot { it in without }
                    val read = named.isNotEmpty() && "legacyId" !in named && fields.containsAll(named)
                    (named to index.deletedLeftOut).takeIf { read }
                }
            val declared = entry.writer.unique.toMutableList()
            val liveOnly = add(declared, indexes)
            val rules =
                declared.filter { rule -> rule.fields.isNotEmpty() && rule.fields.all { it in fields } }.map { declaration ->
                    val held = declaration.fields.all { records.has(type, it) }
                    val types = declaration.fields.map { if (records.has(type, it)) records.propertyType(type, it) else String::class.java }
                    val rule =
                        Rule(
                            declaration,
                            types,
                            declaration.fields.map { it in table.ignoreCase },
                            declaration.fields.map { it in table.ignoreAccents },
                            declaration.fields.map { it in table.ignoreTrailing },
                        )
                    if (held) {
                        records.holders(type, declaration.fields, withDeleted = declaration !in liveOnly) { id, values ->
                            rule.key(values.mapIndexed { i, value -> canonical(value, types[i]) })?.let { key ->
                                rule.claimed.getOrPut(key) { mutableListOf() } += Holder(id, null)
                            }
                        }
                    }
                    rule
                }
            return PlanUnique(rules, mine)
        }

        /**
         * Adds the rules of the [indexes] to those of the writer, and answers which rules leave deleted records out: a
         * deleted record does not hold their values. An index that counts deleted records decides over one that does not.
         */
        fun add(
            rules: MutableList<LoadUniqueRule>,
            indexes: List<Pair<List<String>, Boolean>>,
        ): Set<LoadUniqueRule> {
            val liveOnly = HashSet<LoadUniqueRule>()
            val withDeleted = HashSet<LoadUniqueRule>()
            for ((named, deletedLeftOut) in indexes) {
                val same =
                    rules.firstOrNull { it.fields.toSet() == named.toSet() }
                        ?: LoadUniqueRule(named, Codes.DUPLICATE).also { rules += it }
                (if (deletedLeftOut) liveOnly else withDeleted) += same
            }
            return liveOnly - withDeleted
        }

        /** The one form of a value of a property of [type], for a value of the old data and for one of a record. */
        fun canonical(
            value: Any,
            type: Class<*>,
        ): String {
            // Not trimmed: what the run writes is trimmed already, and to an index ' x' and 'x' are two values.
            val text = written(value)
            return typed(text, type) ?: text
        }

        private fun written(value: Any): String =
            when (value) {
                is ByteArray -> Base64.getEncoder().encodeToString(value)

                is Enum<*> -> value.name

                is OffsetDateTime -> value.toInstant().toString()

                is ZonedDateTime -> value.toInstant().toString()

                // A moment kept without its zone is the universal time that was written.
                is LocalDateTime -> value.toInstant(ZoneOffset.UTC).toString()

                else -> value.toString()
            }

        // Null where the text has no other form for the type.
        private fun typed(
            text: String,
            type: Class<*>,
        ): String? {
            val boxed = type.kotlin.javaObjectType
            return when {
                type.isEnum -> type.enumConstants.map { (it as Enum<*>).name }.firstOrNull { it.equals(text, ignoreCase = true) }
                boxed == Boolean::class.javaObjectType -> text.lowercase(Locale.ROOT).toBooleanStrictOrNull()?.toString()
                Number::class.java.isAssignableFrom(boxed) -> text.toBigDecimalOrNull()?.stripTrailingZeros()?.toPlainString()
                type == UUID::class.java -> LoadValues.uuid(text)?.toString()
                type == Instant::class.java || type == OffsetDateTime::class.java -> moment(text)
                else -> null
            }
        }

        private fun moment(text: String): String? =
            try {
                OffsetDateTime.parse(text).toInstant().toString()
            } catch (
                @Suppress("SwallowedException") other: DateTimeParseException,
            ) {
                null
            }
    }
}
