package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.lines.LinesOf
import com.eolentislabs.eolent.kernel.lines.RecordLine
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.TreeMap
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.KProperty1
import kotlin.reflect.full.memberProperties
import kotlin.reflect.jvm.isAccessible

/** What one check compares. */
public class LoadCheckRequest(
    /** The mapping; its `checks` say what is compared. */
    public val mapping: LoadMapping,
    /** The old system. */
    public val source: LoadSource,
    /** The tenant that was loaded into. */
    public val tenantId: UUID,
    /**
     * The text of `load/accepted.json`: the differences a person has accepted, each with its reason. Null when there is no
     * such file.
     */
    public val accepted: String? = null,
    /**
     * The folder that gets `report.html` and `report.json`; null writes no file, and then a pass is not recorded. The
     * files hold personal data.
     */
    public val reportFolder: Path? = null,
    /** The version of the application, for the report. */
    public val applicationVersion: String? = null,
    /** False records no pass: the check does not count for a close. One that fails still takes an earlier pass away. */
    public val record: Boolean = true,
)

/** One group of a check in code: the old value and the new one. A difference is judged like that of any check. */
public data class LoadCheckSum(
    val group: String?,
    val source: BigDecimal,
    val target: BigDecimal,
)

/**
 * A check that a mapping cannot say, such as a stored balance of the old system against a computed one (hub
 * `spec/load.md` section 12.2); a load program declares each as a bean. It runs as the system in the tenant that was
 * loaded, reads both sides and writes nothing.
 */
public class LoadCheck(
    public val id: String,
    /**
     * The entities whose data it compares, as a mapping names them (`Module.Entity`). An entity that no check of the
     * mapping names is otherwise compared by its rows and numbers alone, and the report says so.
     */
    public val compares: List<String>,
    public val run: (LoadSnapshot) -> List<LoadCheckSum>,
) {
    /** A check that says of no entity that it compares it. */
    public constructor(id: String, run: (LoadSnapshot) -> List<LoadCheckSum>) : this(id, emptyList(), run)
}

private const val SAMPLES = 20

/** Compares the old data with the new (hub `spec/load.md` section 12). */
@Suppress("TooManyFunctions")
internal class LoadChecker(
    private val context: LoadContext,
    private val request: LoadCheckRequest,
    private val plan: LoadPlan,
    private val accepted: LoadAccepted,
) {
    private val source = request.mapping.source

    fun check(): LoadReport = compare()

    // A pass is recorded only when its report is written: close reads it, and a report that nobody has is no check. A
    // check that passed and writes no file leaves the record as it was; one that failed takes a pass away, file or not.
    // The run counts as not passed while the files are written.
    private fun publish(
        report: LoadReport,
        run: Int,
    ) {
        val folder = request.reportFolder
        val passed = report.verdict == "passed"
        if ((folder != null && request.record) || !passed) record(run, false)
        if (folder == null) return
        LoadFiles.folder(folder)
        LoadFiles.write(folder.resolve("report.json"), report.toJson())
        LoadFiles.write(folder.resolve("report.html"), LoadReportHtml.write(report))
        if (passed) record(run, true)
    }

    private fun record(
        run: Int,
        passed: Boolean,
    ) {
        // A check that leaves nothing behind still takes a pass away when the data does not agree.
        if (passed && !request.record) return
        context.unitOfWork.run { context.store.checked(source, run, request.mapping.fingerprint, passed) }
    }

    private fun compare(): LoadReport {
        val state = context.store.state(source)
        val stored = state?.outcome
        if (state == null || !state.finished || stored == null) {
            throw LoadRefusedException("There is nothing to check: no run of the source \"$source\" has finished in this tenant.")
        }
        val outcome = LoadOutcome.parse(stored)
        val lines = context.store.lines(source)
        return request.source.open().use { snapshot ->
            val uncompared = uncompared(snapshot, lines)
            val values = values(snapshot, uncompared.keys, lines)
            val scans =
                plan.entries
                    .map { it.entity }
                    .distinct()
                    .associateWith { scan(it, uncompared[it]) }
            val unloaded = LinkedHashMap<String, Int>()
            val sums =
                sums(snapshot, scans, unloaded) + uncompared.flatMap { (entity, rows) -> sums(entity, rows) } +
                    judged(values.values)
            val rejected =
                lines.filter { it.kind == "rejected" }.map {
                    accepted.rejected(it.entity, it.legacyId, it.field.ifEmpty { null }, it.code)
                }
            val conflicts = lines.filter { it.kind == "conflict" }.map { accepted.conflict(it.entity, it.legacyId) }
            val marks = context.store.allMarks()
            val merged = merged()
            val byRecord = named(marks, merged)
            val passed = passed(sums, rejected, conflicts)
            val report =
                LoadReport(
                    verdict = if (passed) "passed" else "failed",
                    tenantId = request.tenantId,
                    applicationVersion = request.applicationVersion ?: "unknown",
                    mappingFingerprint = outcome.mapping,
                    checkedMappingFingerprint = request.mapping.fingerprint.takeIf { it != outcome.mapping },
                    source = LoadReportSource(source, outcome.readAt),
                    sourceUserCanWrite = outcome.sourceUserCanWrite,
                    counts = outcome.counts,
                    sums = sums,
                    rejected = rejected,
                    marked = marked(marks, byRecord),
                    merged =
                        merged
                            .sortedBy { it.legacyId }
                            .map { LoadReportMerged(it.entity, it.legacyId, byRecord[it.entity to it.newId].orEmpty()) },
                    conflicts = conflicts,
                    listed =
                        lines.filter { it.kind == "listed" }.map { LoadReportListed(it.entity, it.legacyId, it.code) } +
                            values.values.flatMap { it.differing } +
                            accepted.unused(),
                    changedValues = outcome.changedValues,
                    unloaded = unloaded.filterValues { it > 0 }.map { LoadReportUnloaded(it.key, it.value) },
                    samples = samples(snapshot, scans),
                    notCompared = uncompared.map { notCompared(it.key, it.value, values.getValue(it.key)) },
                )
            publish(report, state.run)
            report
        }
    }

    // The values of the entities that no check names, record by record.
    private fun values(
        snapshot: LoadSnapshot,
        entities: Set<String>,
        lines: List<LineRow>,
    ): Map<String, ComparedValues> =
        entities.associateWith { entity ->
            LoadValueCheck(context, plan, source, entity, plan.entries.filter { it.entity == entity }).compare(snapshot, lines)
        }

    private fun judged(values: Collection<ComparedValues>): List<LoadReportSum> =
        values.flatMap { compared -> compared.sums.map { accepted.sum(it.check, null, it.source, it.target, null) } }

    private fun notCompared(
        entity: String,
        rows: Unchecked,
        values: ComparedValues,
    ) = LoadReportNotCompared(entity, rows.fields, values.fields, values.uncompared)

    // There is no tolerance.
    private fun passed(
        sums: List<LoadReportSum>,
        rejected: List<LoadReportRow>,
        conflicts: List<LoadReportConflict>,
    ): Boolean = sums.all { it.accepted || it.difference == "0" } && rejected.all { it.accepted } && conflicts.all { it.accepted }

    // The merged rows of this source.
    private fun merged(): List<MapRow> =
        plan.entries
            .map { it.entity }
            .distinct()
            .flatMap(context.store::mergedRows)
            .filter { it.legacyId.startsWith("$source:") }

    // The legacy identifier of each record that the report names: a marked one, or one that rows were merged into.
    private fun named(
        marks: List<MarkRow>,
        merged: List<MapRow>,
    ): Map<Pair<String, UUID>, String> {
        val wanted = marks.map { it.entity to it.id } + merged.map { it.entity to it.newId }
        val entities = plan.entries.map { it.entity }.toSet()
        return wanted
            .filter { it.first in entities }
            .groupBy({ it.first }, { it.second })
            .flatMap { (entity, ids) -> context.store.byRecords(entity, ids) }
            .filter { it.state != MERGED && it.legacyId.startsWith("$source:") }
            .groupBy { it.entity to it.newId }
            .mapValues { rows -> rows.value.minOf { it.legacyId } }
    }

    // What one pass over the records of an entity gives: the new side of each of its checks, how many records no load
    // made, and the records with the smallest ids, so that two checks show the same samples.
    private class Scan {
        val now = HashMap<MappingCheck, TreeMap<String, BigDecimal>>()
        var unloaded = 0
        val samples = TreeMap<String, Pair<UUID, Any>>()
    }

    // The records are read once per entity, a page at a time, with the rows of the load map for that page only.
    private fun scan(
        entity: String,
        unchecked: Unchecked?,
    ): Scan {
        val scan = Scan()
        val entries = plan.entries.filter { it.entity == entity }
        val checks =
            request.mapping.checks.filter { it.entity == entity }.map { check ->
                val now = TreeMap<String, BigDecimal>(order(check))
                scan.now[check] = now
                val prefixes = entries.filter { it.mapping.from == check.table }.map { "$source:${it.mapping.name}:" }
                Triple(check, prefixes, now)
            }
        context.unitOfWork.run {
            context.records.pages(entries.first().writer.recordType) { page ->
                val rows = context.store.byRecords(entity, page.map { it.first }).groupBy { it.newId }
                for ((id, record) in page) {
                    val stands = rows[id]
                    if (stands == null) {
                        scan.unloaded++
                        continue
                    }
                    // A count counts the old rows the records stand for, so merged rows count too; a sum counts each
                    // record once.
                    for ((check, prefixes, now) in checks) {
                        val count = stands.count { row -> prefixes.any(row.legacyId::startsWith) }
                        if (count > 0) add(check, record, count, now)
                    }
                    unchecked?.let { found(it, record, stands) }
                    if (stands.any { it.state != MERGED && it.legacyId.startsWith("$source:") }) {
                        scan.samples[id.toString()] = id to record
                        if (scan.samples.size > SAMPLES) scan.samples.pollLastEntry()
                    }
                }
            }
        }
        return scan
    }

    // What is compared of an entity that no check names (spec/load.md section 12.2). The old side is added up while the
    // table is read; of the rows only their short keys are kept, to tell which records stand for them.
    private class Unchecked(
        val fields: List<String>,
    ) {
        /** The old rows that the entries read and keep, without those the last run lists as having no record. */
        val rows = HashSet<UUID>()
        val old = MutableList(fields.size) { BigDecimal.ZERO }

        /** The part of [old] that rows merged into another hold. */
        val merged = MutableList(fields.size) { BigDecimal.ZERO }
        val now = MutableList(fields.size) { BigDecimal.ZERO }
        var present = 0
        var oldUnreadable = 0
        var newUnreadable = 0
    }

    // The entities that no check of the mapping names and no check in code says it compares.
    private fun uncompared(
        snapshot: LoadSnapshot,
        lines: List<LineRow>,
    ): Map<String, Unchecked> {
        val compared = request.mapping.checks.map { it.entity } + context.checks.flatMap { it.compares }
        return plan.entries
            .groupBy { it.entity }
            .filterKeys { it !in compared }
            .mapValues { (entity, entries) -> unchecked(snapshot, entity, entries, lines) }
    }

    private fun unchecked(
        snapshot: LoadSnapshot,
        entity: String,
        entries: List<PlanEntry>,
        lines: List<LineRow>,
    ): Unchecked {
        // A number that every entry takes from a column as it is.
        val properties = properties(entries.first().writer.recordType)
        val unchecked =
            Unchecked(
                entries
                    .first()
                    .fields
                    .map { it.name }
                    .filter { name ->
                        properties[name]?.returnType?.classifier == BigDecimal::class &&
                            entries.all { entry -> entry.fields.any { it.name == name && plain(it.rule) } }
                    },
            )
        val listed =
            lines
                .filter { it.entity == entity }
                .filter { it.kind == "rejected" || (it.kind == "listed" && it.code !in WITH_RECORD) }
                .map { it.legacyId }
                .toSet()
        val apart =
            context.store
                .mergedRows(entity)
                .map { it.legacyId }
                .toSet()
        for (entry in entries) {
            val columns =
                unchecked.fields.map { name ->
                    entry.columns.getValue(
                        entry.fields
                            .first { it.name == name }
                            .columns
                            .single(),
                    )
                }
            snapshot.read(entry.read) { row ->
                if (!LoadValues.keeps(entry, row)) return@read
                // A row without a usable key was rejected by the run.
                val id = legacyId(entry, row)
                if (id == null || id in listed || !unchecked.rows.add(LegacyIds.short(id))) return@read
                add(unchecked, columns.map { amount(row[it]) }, id in apart)
            }
        }
        return unchecked
    }

    private fun add(
        unchecked: Unchecked,
        values: List<BigDecimal?>,
        merged: Boolean,
    ) {
        values.forEachIndexed { index, part ->
            if (part == null) {
                unchecked.oldUnreadable++
            } else {
                unchecked.old[index] += part
                if (merged) unchecked.merged[index] += part
            }
        }
    }

    private fun plain(rule: MappingRule): Boolean =
        rule.column != null && rule.map == null && rule.transform == null && rule.default == null && !rule.round

    // A record of an old row that is still read: its values count once, however many rows were merged into it.
    private fun found(
        unchecked: Unchecked,
        record: Any,
        stands: List<MapRow>,
    ) {
        val rows = stands.count { it.legacyId.startsWith("$source:") && LegacyIds.short(it.legacyId) in unchecked.rows }
        if (rows == 0) return
        unchecked.present += rows
        unchecked.fields.forEachIndexed { index, name ->
            val part = amount(read(record, name))
            if (part == null) unchecked.newUnreadable++ else unchecked.now[index] += part
        }
    }

    private fun sums(
        entity: String,
        unchecked: Unchecked,
    ): List<LoadReportSum> {
        fun judged(
            check: String,
            old: BigDecimal,
            new: BigDecimal,
            merged: BigDecimal = BigDecimal.ZERO,
        ) = accepted.sum(check, null, old, new, null, merged.negate())

        // The rows that have a record, and those that are missing.
        val rows = judged("rows:$entity", unchecked.rows.size.toBigDecimal(), unchecked.present.toBigDecimal())
        val numbers =
            unchecked.fields.mapIndexed { index, name ->
                judged("sum:$entity.$name", unchecked.old[index], unchecked.now[index], unchecked.merged[index])
            }
        if (unchecked.oldUnreadable == 0 && unchecked.newUnreadable == 0) return listOf(rows) + numbers
        val old = unchecked.oldUnreadable.toBigDecimal()
        return listOf(rows) + numbers +
            accepted.sum("rows:$entity", UNREADABLE, old, unchecked.newUnreadable.toBigDecimal(), null)
    }

    // The new side of an enum is the name of its value; the old database often writes it in another case.
    private fun order(check: MappingCheck): Comparator<String> {
        val type =
            plan.entries
                .first { it.entity == check.entity && it.mapping.from == check.table }
                .writer.recordType
        val property = check.targetBy?.let { properties(type).getValue(it) }
        val enumeration = (property?.returnType?.classifier as? KClass<*>)?.java?.isEnum == true
        return if (enumeration) String.CASE_INSENSITIVE_ORDER else naturalOrder()
    }

    private fun sums(
        snapshot: LoadSnapshot,
        scans: Map<String, Scan>,
        unloaded: MutableMap<String, Int>,
    ): List<LoadReportSum> {
        val sums = mutableListOf<LoadReportSum>()
        for (check in request.mapping.checks) {
            val scan = scans.getValue(check.entity)
            unloaded[check.entity] = scan.unloaded
            sums +=
                sum(snapshot, check, scan.now.getValue(check)).map {
                    val group = if (check.by == null) null else it.group
                    accepted.sum(check.id, group, it.source, it.target, check.expected, it.merged.negate())
                }
        }
        for (special in context.checks) {
            sums += special.run(snapshot).map { accepted.sum(special.id, it.group, it.source, it.target, null) }
        }
        return sums
    }

    // One check: the old side by its own query of the table, the new side from the records the map holds for it, group by
    // group.
    private fun sum(
        snapshot: LoadSnapshot,
        check: MappingCheck,
        now: TreeMap<String, BigDecimal>,
    ): List<Group> {
        val entries = plan.entries.filter { it.entity == check.entity && it.mapping.from == check.table }
        val order = order(check)
        val old = TreeMap<String, BigDecimal>(order)
        // The rows that were merged into another: a sum of the new records holds none of their amounts.
        val apart =
            if (check.kind == SUM) {
                context.store
                    .mergedRows(check.entity)
                    .map { it.legacyId }
                    .toSet()
            } else {
                emptySet()
            }
        val merged = TreeMap<String, BigDecimal>(order)
        old(snapshot, check, entries.first(), apart.isNotEmpty(), old) { row, group, amount ->
            if (apart.isNotEmpty() && entries.any { legacyId(it, row) in apart }) merged.merge(group, amount, BigDecimal::add)
        }
        val groups = TreeMap<String, Unit>(order)
        (old.keys + now.keys).forEach { groups[it] = Unit }
        if (groups.isEmpty() && check.by == null) groups[""] = Unit
        return groups.keys.map {
            Group(it, old[it] ?: BigDecimal.ZERO, now[it] ?: BigDecimal.ZERO, merged[it] ?: BigDecimal.ZERO)
        }
    }

    private class Group(
        val group: String,
        val source: BigDecimal,
        val target: BigDecimal,
        val merged: BigDecimal,
    )

    // Adds what a loaded record holds to its group; [rows] is the number of old rows it stands for.
    private fun add(
        check: MappingCheck,
        record: Any,
        rows: Int,
        now: TreeMap<String, BigDecimal>,
    ) {
        val group = check.targetBy?.let { groupOf(check, read(record, it)) }.orEmpty()
        var amount = rows.toBigDecimal()
        if (check.kind == SUM) {
            val part = amount(read(record, checkNotNull(check.field)))
            // Counted apart, as on the old side.
            if (part == null) now.merge(UNREADABLE, BigDecimal.ONE, BigDecimal::add)
            amount = part ?: BigDecimal.ZERO
        }
        now.merge(group, amount, BigDecimal::add)
    }

    private fun groupOf(
        check: MappingCheck,
        value: Any?,
    ): String = if (check.by.orEmpty().startsWith("month(")) month(plan.timeZone, value) else groupText(value)

    // The old side is its own query of the table (spec section 12.2): the entry's `where` does not apply to it, so that a
    // condition that leaves out too much shows as a difference. The check's `only` says which old rows it counts.
    private fun old(
        snapshot: LoadSnapshot,
        check: MappingCheck,
        entry: PlanEntry,
        setsApart: Boolean,
        old: TreeMap<String, BigDecimal>,
        added: (List<Any?>, String, BigDecimal) -> Unit,
    ) {
        val grouped = check.by
        val column = if (grouped != null && grouped.startsWith("month(") && grouped.endsWith(")")) grouped.drop(6).dropLast(1) else grouped

        fun bare(name: String) = name.removePrefix("${check.table}.")

        val key = checkKey(entry, setsApart)
        val names = key + (check.columns + listOfNotNull(column, check.only?.column)).map(::bare)

        fun secret(name: String) = LoadPlan.isSecretName(name) || "${check.table}.$name" in request.mapping.secretColumns
        if (names.any(::secret)) {
            throw LoadRefusedException("The check \"${check.id}\" names a secret column, which is never read.")
        }
        val read = LoadRead(check.table, null, emptyList(), names.map { LoadColumn(null, it) }, key.size, ::secret)
        readChecked(snapshot, check, read) { row ->
            fun value(name: String): Any? {
                val wanted = bare(name)
                return row[(key.size until names.size).first { names[it] == wanted }]
            }
            val only = check.only
            if (only != null && !LoadValues.holds(listOf(only), ::value)) return@readChecked
            var group = if (column == null) "" else groupOf(check, value(column))
            check.map?.get(group)?.let { group = groupText(it) }
            val amount = total(check, ::value, old)
            old.merge(group, amount, BigDecimal::add)
            added(row, group, amount)
        }
    }

    // What one old row adds: itself to a count, the sum of its columns to a sum.
    private fun total(
        check: MappingCheck,
        value: (String) -> Any?,
        old: TreeMap<String, BigDecimal>,
    ): BigDecimal {
        if (check.kind != SUM) return BigDecimal.ONE
        var total = BigDecimal.ZERO
        for (name in check.columns) {
            val part = amount(value(name))
            // Counted apart, so that it is seen and judged.
            if (part == null) old.merge(UNREADABLE, BigDecimal.ONE, BigDecimal::add) else total += part
        }
        return total
    }

    private fun marked(
        marks: List<MarkRow>,
        byRecord: Map<Pair<String, UUID>, String>,
    ): List<LoadReportMark> =
        marks
            .mapNotNull { mark ->
                byRecord[mark.entity to mark.id]?.let { LoadReportMark(mark.entity, it, mark.id, mark.field, mark.code) }
            }.sortedWith(compareBy({ it.legacyId }, { it.code }, { it.field }))

    // The sampled records, each with its old row.
    private fun samples(
        snapshot: LoadSnapshot,
        scans: Map<String, Scan>,
    ): List<LoadReportSample> =
        plan.entries.groupBy { it.entity }.flatMap { (entity, entries) ->
            val chosen =
                scans
                    .getValue(entity)
                    .samples.values
                    .toMap()
            val loaded =
                context.store
                    .byRecords(entity, chosen.keys)
                    .filter { it.state != MERGED && it.legacyId.startsWith("$source:") }
                    .associate { it.legacyId to it.newId }
            val found = mutableListOf<LoadReportSample>()
            for (entry in entries) {
                snapshot.read(entry.read) { row ->
                    val legacyId = legacyId(entry, row) ?: return@read
                    val id = loaded[legacyId] ?: return@read
                    val record = chosen[id] ?: return@read
                    found +=
                        LoadReportSample(
                            entry.entity,
                            legacyId,
                            id,
                            entry.columns.entries.associate { (name, at) -> name to row[at]?.let(::groupText) },
                            entry.fields.associate { field -> field.name to loaded(record, field)?.let(::shown) },
                        )
                }
            }
            found.distinctBy { it.id }.sortedBy { it.id.toString() }
        }

    // Null for a row without a usable key, which the run rejected.
    private fun legacyId(
        entry: PlanEntry,
        row: List<Any?>,
    ): String? =
        try {
            LoadValues.key(row.take(entry.read.keyLength))?.let { LegacyIds.of(source, entry.mapping.name, it).value }
        } catch (
            @Suppress("SwallowedException") bad: com.eolentislabs.eolent.kernel.loading.LoadRowException,
        ) {
            null
        }

    // The value of a field of a loaded record. A line holds the id of its record as `recordId`, whatever the request of
    // its load calls it.
    private fun loaded(
        record: Any,
        field: PlanField,
    ): Any? {
        val parent =
            record::class
                .java
                .getAnnotation(LinesOf::class.java)
                ?.record
        val ofParent = field.target != null && field.name !in properties(record::class) && field.target.writer.recordType == parent
        return if (record is RecordLine && ofParent) record.recordId else read(record, field.name)
    }

    // The value of a property of a record; null when it has no such property.
    private fun read(
        record: Any,
        name: String,
    ): Any? {
        val property = properties(record::class)[name] ?: return null
        return property.getter.call(record)
    }

    // Looked up once for each class, not for every value that is read.
    private val properties = HashMap<KClass<*>, Map<String, KProperty1<out Any, *>>>()

    private fun properties(type: KClass<*>): Map<String, KProperty1<out Any, *>> =
        properties.getOrPut(type) { type.memberProperties.onEach { it.isAccessible = true }.associateBy { it.name } }

    private fun amount(value: Any?): BigDecimal? =
        when (value) {
            null -> BigDecimal.ZERO
            is BigDecimal -> value
            is BigInteger -> value.toBigDecimal()
            is Byte, is Short, is Int, is Long -> BigDecimal.valueOf((value as Number).toLong())
            is Double, is Float -> value.toString().toBigDecimalOrNull()
            is String -> if (value.isBlank()) BigDecimal.ZERO else value.trim().toBigDecimalOrNull()
            else -> null
        }

    private fun groupText(value: Any?): String =
        when (value) {
            null -> ""
            is Enum<*> -> value.name
            else -> LegacyIds.text(value) ?: value.toString().trim()
        }

    // The month of a date or a moment, in the zone of the mapping.
    private fun month(
        zone: ZoneId,
        value: Any?,
    ): String =
        when (value) {
            is LocalDate -> MONTH.format(value)
            is LocalDateTime -> MONTH.format(value)
            is Instant -> MONTH.format(value.atZone(zone))
            is OffsetDateTime -> MONTH.format(value.atZoneSameInstant(zone))
            is ZonedDateTime -> MONTH.format(value.withZoneSameInstant(zone))
            is String -> monthOfText(zone, value)
            else -> ""
        }

    private fun monthOfText(
        zone: ZoneId,
        text: String,
    ): String {
        val zoned = text.length > DATE_LENGTH && (text.endsWith('Z') || text.lastIndexOfAny(charArrayOf('+', '-')) > DATE_LENGTH)
        val moment = if (zoned) parsed { OffsetDateTime.parse(text.replace(' ', 'T')).atZoneSameInstant(zone) } else null
        val plain =
            moment ?: parsed { LocalDateTime.parse(text.replace(' ', 'T')) } ?: parsed { LocalDate.parse(text) }
        return plain?.let(MONTH::format).orEmpty()
    }

    private fun <T> parsed(parse: () -> T): T? =
        try {
            parse()
        } catch (
            @Suppress("SwallowedException") invalid: DateTimeParseException,
        ) {
            null
        }

    private fun shown(value: Any): String =
        when (value) {
            is Instant -> SHOWN.format(value.atOffset(ZoneOffset.UTC))
            is OffsetDateTime -> SHOWN.format(value)
            else -> groupText(value)
        }

    companion object {
        const val MERGED = "merged"
        const val SUM = "sum"

        /** The codes of the listed rows that have a record, which their being missing does not explain. */
        val WITH_RECORD =
            setOf("kept", "not-updatable", "merge-difference", "merge-refused", "inexact-time", "outside-series", "unmatched-user")
        const val UNREADABLE = "(unreadable values)"
        const val DATE_LENGTH = 10
        val MONTH: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM")
        val SHOWN: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx")
    }
}

// The key only orders the rows and finds the merged ones. The check reads the table, not the query of an entry (spec/load.md
// section 12.2), and the key of such an entry may name columns that only its query has: without merged amounts to set apart
// it is not read. A sum with merged rows still reads it: there a key that only the query has stops the check, which the
// error names.
private fun checkKey(
    entry: PlanEntry,
    setsApart: Boolean,
): List<String> =
    if (entry.mapping.query != null && !setsApart) {
        emptyList()
    } else {
        entry.read.columns
            .take(entry.read.keyLength)
            .map { it.name }
    }

// The database says only a code: which check was being read is said with it.
private fun readChecked(
    snapshot: LoadSnapshot,
    check: MappingCheck,
    read: LoadRead,
    row: (List<Any?>) -> Unit,
) {
    try {
        snapshot.read(read, row)
    } catch (
        // Its message and its trace are kept, and it has no cause: a database's message can repeat values.
        @Suppress("SwallowedException") failed: LoadFailedException,
    ) {
        throw LoadFailedException(
            "The check \"${check.id}\", which reads the table \"${check.table}\" (not the query of an entry): ${failed.message}",
        ).also { it.trace = failed.trace }
    }
}
