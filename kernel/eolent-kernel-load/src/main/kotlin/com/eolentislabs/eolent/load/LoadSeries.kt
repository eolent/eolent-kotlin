package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import org.springframework.aop.support.AopUtils
import java.util.UUID
import kotlin.reflect.full.allSuperclasses
import kotlin.reflect.full.declaredMemberFunctions

/**
 * Says which gap-free series the numbers of a field belong to, for a field that a series of a mapping names (hub
 * `spec/load.md` section 9.5); a load program declares each as a bean. [key] is given the year of the number, or null when
 * the shape has none, and returns the key the module uses for that series. Fields that share a series give the same key.
 */
public class LoadSeries(
    /** The entity as a mapping names it, `Module.Entity`. */
    public val entity: String,
    /** The field of the create request, which the entity holds under the same name. */
    public val field: String,
    public val key: (Int?) -> String,
)

internal class PlanSeriesField(
    val entry: PlanEntry,
    val field: PlanField,
    val key: (Int?) -> String,
)

/** One series of the mapping: the shape of its numbers and the fields of the entries that hold them. */
internal class PlanSeries(
    val shape: String,
    val fields: List<PlanSeriesField>,
) {
    private val hasYear = "{yyyy}" in shape
    private val pattern =
        Regex(
            shape.split("{n}").joinToString("([0-9]+)") { side ->
                side.split("{yyyy}").joinToString("([0-9]{4})") { if (it.isEmpty()) "" else Regex.escape(it) }
            },
        )
    private val yearFirst = hasYear && shape.indexOf("{yyyy}") < shape.indexOf("{n}")

    /** The year, when the shape has one, and the number; null for a text that does not have the shape. */
    fun parse(text: String): Pair<Int?, Long>? {
        val groups = pattern.matchEntire(text)?.groupValues?.drop(1) ?: return null
        val year = if (hasYear) groups[if (yearFirst) 0 else 1].toInt() else null
        val number = groups[if (yearFirst) 1 else 0].toLongOrNull()
        return if (number == null || number == Long.MAX_VALUE) null else year to number
    }

    fun keyOf(year: Int?): String =
        fields.map { it.key(year) }.distinct().singleOrNull()
            ?: throw LoadRefusedException("The load program gives the fields of the series \"$shape\" different keys.")

    companion object {
        fun read(
            mapping: LoadMapping,
            entries: List<PlanEntry>,
            keys: List<LoadSeries>,
            problems: MutableList<String>,
        ): List<PlanSeries> =
            mapping.series.mapNotNull { one ->
                val where = "series \"${one.shape}\""
                if (one.shape.split("{n}").size != 2 || one.shape.split("{yyyy}").size > 2) {
                    problems += "$where: the shape holds {n} once and {yyyy} at most once"
                    return@mapNotNull null
                }
                val fields =
                    one.fields.flatMap { (entity, name) ->
                        val found =
                            entries
                                .filter { it.entity == entity }
                                .flatMap { entry -> entry.fields.filter { it.name == name }.map { entry to it } }
                        val key = keys.filter { it.entity == entity && it.field == name }.singleOrNull()
                        when {
                            found.isEmpty() -> problems += "$where: no entry writes $entity $name"
                            key == null -> problems += "$where: the load program names no series for $entity $name, or more than one"
                        }
                        if (key == null) emptyList() else found.map { PlanSeriesField(it.first, it.second, key.key) }
                    }
                PlanSeries(one.shape, fields)
            }
    }
}

/** The numbers of the old records: that none would be held twice, and what each series must be raised to (section 9.5). */
internal class LoadSeriesNumbers(
    private val context: LoadContext,
    private val source: String,
    private val tenantId: UUID,
    private val key: LoadKey,
    private val plan: LoadPlan,
    private val users: Map<String, UUID?>,
    private val merged: Map<Pair<String, String>, String>,
) {
    private val highest = LinkedHashMap<String, Long>()
    private val twice = mutableListOf<UUID>()

    /** Reads before anything is written: the highest number of each series key; lists the numbers without the shape. */
    fun check(
        snapshot: LoadSnapshot,
        listed: MutableList<LoadListed>,
    ): Map<String, Long> {
        for (series in plan.series) {
            // Which old row holds each number, by the short form of its entity and legacy identifier.
            val old = HashMap<Pair<Int?, Long>, UUID>()
            for ((entry, fields) in series.fields.groupBy { it.entry }) {
                var previous: String? = null
                snapshot.read(entry.read) { row ->
                    val legacyId = legacyId(entry, row)
                    if (legacyId == null || legacyId == previous) return@read
                    previous = legacyId
                    val kept = LoadValues.keeps(entry, row)
                    // A merged row writes no record, so it holds no number.
                    val holds = kept && (entry.entity to legacyId) !in merged
                    for (text in fields.mapNotNull { textOf(entry, it.field, row) }) {
                        // Every row raises the series; only a row the entry keeps holds a number or is listed.
                        val number = note(series, text)
                        if (kept && number == null) listed += LoadListed(entry.entity, legacyId, "outside-series")
                        if (holds && number != null) hold(old, number, entry.entity, legacyId)
                    }
                }
            }
            checkRecords(series, old)
        }
        if (twice.isNotEmpty()) {
            throw LoadRefusedException(
                "The load would make ${twice.size} old numbers of a series twice. The records concerned include " +
                    "${twice.distinct().take(SHOWN).joinToString()}.",
            )
        }
        return highest
    }

    // The year and the number of a text with the shape, noted as a number of its series; null for any other text.
    private fun note(
        series: PlanSeries,
        text: String,
    ): Pair<Int?, Long>? = series.parse(text)?.also { highest.merge(series.keyOf(it.first), it.second, ::maxOf) }

    private fun holder(
        entity: String,
        legacyId: String,
    ): UUID = LegacyIds.short(entity + "\n" + legacyId)

    // One old row may hold its number in two fields of the series.
    private fun hold(
        old: HashMap<Pair<Int?, Long>, UUID>,
        number: Pair<Int?, Long>,
        entity: String,
        legacyId: String,
    ) {
        val holder = holder(entity, legacyId)
        val other = old.putIfAbsent(number, holder)
        if (other != null && other != holder) twice += key.idOf(tenantId, entity, legacyId)
    }

    // A record that is here already, typed by a person or loaded from another old row, holds its number.
    private fun checkRecords(
        series: PlanSeries,
        old: Map<Pair<Int?, Long>, UUID>,
    ) {
        for (field in series.fields.distinctBy { it.entry.entity to it.field.name }) {
            val entity = field.entry.entity
            context.unitOfWork.run {
                val same = mutableListOf<Pair<UUID, UUID>>()

                // Whose old row a record with the number of an old row is: it holds that number rightly when it is the same row.
                fun look() {
                    val loaded = context.store.loadedFrom(entity, same.map { it.first })
                    same.forEach { (id, holder) ->
                        val from = loaded[id]
                        if (from == null || holder(entity, from) != holder) twice += id
                    }
                    same.clear()
                }
                context.records.values(field.entry.writer.recordType, field.field.name) { id, value ->
                    val holder = series.parse(LegacyIds.text(value) ?: return@values)?.let(old::get) ?: return@values
                    same += id to holder
                    if (same.size == LOOKED) look()
                }
                look()
            }
        }
    }

    private fun legacyId(
        entry: PlanEntry,
        row: List<Any?>,
    ): String? =
        try {
            LoadValues.key(row.take(entry.read.keyLength))?.let { LegacyIds.of(source, entry.mapping.name, it).value }
        } catch (
            @Suppress("SwallowedException") bad: LoadRowException,
        ) {
            null
        }

    private fun textOf(
        entry: PlanEntry,
        field: PlanField,
        row: List<Any?>,
    ): String? =
        try {
            LoadValues.convert(plan, entry, field, row, PreparedRow(), users)?.second
        } catch (
            @Suppress("SwallowedException") bad: LoadRowException,
        ) {
            null
        }

    companion object {
        /**
         * Why a run would be refused when it raises, found without writing: the store leaves `raise` as the interface has
         * it, which only throws. Null when there is no such reason.
         */
        fun whyNotRaised(
            context: LoadContext,
            numbers: Map<String, Long>,
        ): String? {
            if (numbers.isEmpty()) return null
            val type = context.sequences?.let { AopUtils.getTargetClass(it).kotlin }
            val raises =
                type != null &&
                    (listOf(type) + type.allSuperclasses)
                        .filter { it != SequenceAdmin::class }
                        .any { one -> one.declaredMemberFunctions.any { it.name == "raise" } }
            return if (raises) null else CANNOT_RAISE
        }

        /** Raises each series, in one transaction: a store that cannot do it says so before anything is written. */
        fun raise(
            context: LoadContext,
            numbers: Map<String, Long>,
        ) {
            if (numbers.isEmpty()) return
            val admin = context.sequences ?: throw LoadRefusedException(CANNOT_RAISE)
            try {
                context.unitOfWork.run { numbers.forEach(admin::raise) }
            } catch (
                @Suppress("SwallowedException") unsupported: UnsupportedOperationException,
            ) {
                throw LoadRefusedException(CANNOT_RAISE)
            }
        }

        private const val SHOWN = 10
        private const val LOOKED = 500
        private const val CANNOT_RAISE = "The store of the number series of this application cannot raise a series (SequenceAdmin.raise)."
    }
}
