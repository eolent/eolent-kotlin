package com.eolentislabs.eolent.load

import java.math.BigDecimal
import java.text.Normalizer
import java.time.OffsetDateTime
import java.time.ZonedDateTime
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
    val ignoreCase: Boolean,
    val ignoreAccents: Boolean,
) {
    val claimed = LinkedHashMap<String, MutableList<Holder>>()

    // Null when the form in which the module compares leaves nothing of a part: the field is empty then.
    fun key(parts: List<String>): String? {
        val compared = parts.map(declared.compare)
        if (compared.any { it.isEmpty() }) return null
        var key = compared.joinToString("\u001f")
        if (ignoreAccents) key = MARKS.replace(Normalizer.normalize(key, Normalizer.Form.NFD), "")
        return if (ignoreCase) key.uppercase(Locale.ROOT) else key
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
                rule.declared.fields.map { name ->
                    val reference = row.references.firstOrNull { it.first.name == name }
                    if (reference != null) {
                        val (old, record) = referred(reference.first, reference.second)
                        record?.toString() ?: "row $old"
                    } else {
                        row.values[name]?.let(::canonical).orEmpty()
                    }
                }
            if (parts.any { it.isEmpty() }) null else rule.key(parts)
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
        val taken =
            rules.zip(values).mapNotNull { (rule, value) ->
                val holders = value?.let(rule.claimed::get)
                holders?.takeIf { all -> all.any { it.record == null || it.record != own } }?.let { rule to it }
            }
        taken.forEach { (_, holders) -> holders += Holder(own, legacyId) }
        taken.firstOrNull()?.let { (rule, _) -> return rule.declared.code to rule.declared.fields.joinToString("+") }
        rules.zip(values).forEach { (rule, value) ->
            if (value != null) rule.claimed.getOrPut(value) { mutableListOf() } += Holder(own, legacyId)
        }
        return null
    }

    fun repeats(entity: String): List<LoadPlanRepeat> {
        val oldOf = mine.entries.associate { it.value to it.key }
        return rules.flatMap { rule ->
            rule.claimed.values.mapNotNull { holders ->
                // The row whose record holds it comes first, as it is the one that stays.
                val rows = holders.filter { it.legacyId != null }.sortedBy { it.record == null }.map { it.legacyId!! }
                // A record that the application holds and that is not one of these rows.
                val already =
                    holders.any { holder ->
                        holder.legacyId == null && oldOf[holder.record].let { old -> rows.none { LegacyIds.short(it) == old } }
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
            val indexes = records.uniqueIndexes(type)
            val declared = entry.writer.unique.toMutableList()
            val without = setOf("tenantId")
            indexes.forEach { index ->
                val named = index.properties.filterNot { it in without }
                val read = named.isNotEmpty() && "legacyId" !in named && fields.containsAll(named)
                if (read && declared.none { it.fields.toSet() == named.toSet() }) {
                    declared += LoadUniqueRule(named, Codes.DUPLICATE)
                }
            }
            val rules =
                declared.filter { rule -> rule.fields.isNotEmpty() && rule.fields.all { it in fields } }.map { declaration ->
                    val index =
                        indexes.firstOrNull {
                            it.properties.filterNot { name -> name in without }.toSet() ==
                                declaration.fields.toSet()
                        }
                    val rule = Rule(declaration, index?.ignoreCase == true, index?.ignoreAccents == true)
                    if (declaration.fields.all { records.has(type, it) }) {
                        records.holders(type, declaration.fields) { id, values ->
                            rule.key(values.map(::canonical))?.let { key ->
                                rule.claimed.getOrPut(key) { mutableListOf() } += Holder(id, null)
                            }
                        }
                    }
                    rule
                }
            return PlanUnique(rules, mine)
        }

        private fun canonical(value: Any): String =
            when (value) {
                is Number -> BigDecimal(value.toString()).stripTrailingZeros().toPlainString()
                is OffsetDateTime -> value.toInstant().toString()
                is ZonedDateTime -> value.toInstant().toString()
                is Enum<*> -> value.name
                else -> value.toString().trim()
            }
    }
}
