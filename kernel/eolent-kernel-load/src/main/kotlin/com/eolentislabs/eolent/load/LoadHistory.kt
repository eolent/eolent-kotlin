package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.audit.AuditChange
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditRedaction
import com.eolentislabs.eolent.kernel.audit.CarriedAuditEntry
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import java.time.Instant
import java.util.UUID
import kotlin.reflect.KClass
import kotlin.reflect.full.primaryConstructor

// The old change history (hub spec/load.md section 7.2): what a part of "history" reads, one old change turned into an
// audit entry, and the run that publishes them.

internal class MappingHistory(
    val entity: String,
    val table: String,
    val from: String,
    val key: List<String>,
    val record: List<String>,
    val at: String,
    val user: String?,
    val kindColumn: String,
    val kinds: Map<String, String>,
    val changes: List<MappingChange>,
)

internal class MappingChange(
    val field: String,
    val old: String?,
    val new: String?,
    val conditions: List<MappingCondition>,
    val confirmed: Boolean,
)

/** A carried field: with its values when [field] is set, else `redacted` and nothing read from the old values. */
internal class PlanChange(
    val mapping: MappingChange,
    val field: PlanField?,
)

internal class PlanHistory(
    val mapping: MappingHistory,
    /** The entry that loads the records: its name is the one in their legacy identifiers. */
    val entry: PlanEntry,
    val read: LoadRead,
    val columns: Map<String, Int>,
    val changes: List<PlanChange>,
) {
    val entity: String get() = entry.entity

    companion object {
        fun build(
            mapping: LoadMapping,
            entries: List<PlanEntry>,
            modules: ModuleSet,
            problems: MutableList<String>,
        ): List<PlanHistory> = mapping.history.mapNotNull { planned(mapping, it, entries, modules, problems) }

        private fun planned(
            source: LoadMapping,
            history: MappingHistory,
            entries: List<PlanEntry>,
            modules: ModuleSet,
            problems: MutableList<String>,
        ): PlanHistory? {
            val where = "history of ${history.entity} from ${history.from}"
            val before = problems.size
            val entry = entries.firstOrNull { it.entity == history.entity && it.mapping.name == history.table }
            if (entry == null) {
                problems += "$where: no entry writes ${history.entity} with the name \"${history.table}\""
                return null
            }
            if (source.history.count { it.entity == history.entity && it.from == history.from } > 1) {
                problems += "$where: two parts read the same table, and their changes would have the same identifiers"
            }
            checkPrefix(source.source, history.from, where, problems)
            val declared = checkNotNull(modules.find(entry.writer.module)).entities.first { it.name == entry.writer.entity }
            // Without the audit module the entries would be lost, while the map says that they were published.
            if (!declared.auditing || modules.find("audit") == null) {
                problems += "$where: the entity has no audit log, so no history can be carried"
            }

            val table = LoadOneTable(source, history.from, where, "the changes", problems)
            history.key.forEach(table::column)
            val keyLength = table.size
            (history.record + history.at + history.kindColumn + listOfNotNull(history.user)).forEach(table::column)

            val changes = changes(history, entry, declared.sensitiveProperties, table, where, problems)
            if (problems.size != before) return null
            return PlanHistory(history, entry, table.read(keyLength), table.columns, changes)
        }

        private fun changes(
            history: MappingHistory,
            entry: PlanEntry,
            sensitive: List<String>,
            table: LoadOneTable,
            where: String,
            problems: MutableList<String>,
        ): List<PlanChange> {
            val parameters =
                entry.writer.request.primaryConstructor
                    ?.parameters
                    .orEmpty()
                    .associateBy { it.name }
            return history.changes.mapNotNull { change ->
                val parameter = parameters[change.field]
                if (parameter == null) {
                    problems += "$where: \"${change.field}\" is not a field of the create request"
                    return@mapNotNull null
                }
                change.conditions.forEach { table.column(it.column) }
                val type = parameter.type.classifier as? KClass<*>
                if (type == null || redacted(change, entry.mapping.fields[change.field], type, sensitive)) {
                    return@mapNotNull PlanChange(change, null)
                }
                listOfNotNull(change.old, change.new).forEach(table::column)
                val planned = entry.fields.firstOrNull { it.name == change.field }
                val rule = entry.mapping.fields[change.field] ?: MappingRule.NONE
                PlanChange(change, PlanField(change.field, type, rule, emptyList(), planned?.transform, null, planned?.scale))
            }
        }

        // A secret, a sensitive property, a reference and every id: that the field changed, never what it held. A text,
        // free JSON included, only when a person confirmed that it names nobody.
        private fun redacted(
            change: MappingChange,
            rule: MappingRule?,
            type: KClass<*>,
            sensitive: List<String>,
        ): Boolean {
            val reference = rule?.ref != null || rule?.user != null
            val id = type == UUID::class || type == ByteArray::class
            val text = type == String::class || type == JsonField::class
            return AuditRedaction.isSecret(change.field, sensitive) || reference || id ||
                !LoadValues.isSupported(type) || (text && !change.confirmed)
        }
    }
}

/** One old change. [rejection] is why it is not carried; [recordLegacyId] is null when its row names no record. */
internal class PreparedChange {
    var legacyId: String? = null
    var legacyKey: String? = null
    var recordLegacyId: String? = null
    var occurredAt: Instant = Instant.EPOCH
    var inexactTime = false
    var kind = AuditKind.UPDATE
    var user: String? = null
    val changes = mutableListOf<AuditChange>()
    var rejection: LoadRowException? = null
}

private val DIGITS = Regex("[0-9]+")

private val KINDS = mapOf("create" to AuditKind.CREATE, "update" to AuditKind.UPDATE, "delete" to AuditKind.DELETE)

// One throw for each thing a change cannot be read without.
@Suppress("ThrowsCount")
internal fun prepareChange(
    plan: LoadPlan,
    source: String,
    history: PlanHistory,
    row: List<Any?>,
): PreparedChange {
    val prepared = PreparedChange()
    val mapping = history.mapping

    fun at(column: String): Any? = row[history.columns.getValue(column)]
    try {
        val key = LoadValues.key(row.take(history.read.keyLength)) ?: throw LoadRowException(Codes.REQUIRED)
        val id = LegacyIds.of(source, mapping.from, key).value
        prepared.legacyId = id
        prepared.legacyKey = LegacyIds.sha256(id)
        LoadValues.key(mapping.record.map(::at))?.let { prepared.recordLegacyId = LegacyIds.of(source, mapping.table, it).value }

        val old = at(mapping.at) ?: throw LoadRowException(Codes.REQUIRED, mapping.at)
        val moment = LoadValues.moment(plan.timeZone, old) ?: throw LoadRowException(Codes.INVALID, mapping.at)
        prepared.occurredAt = moment.instant
        prepared.inexactTime = moment.inexact
        prepared.kind = kindOf(mapping, at(mapping.kindColumn))

        // An id of the old system and nothing else: a column of names or addresses is left out of the entry.
        mapping.user
            ?.let(::at)
            ?.takeIf { it != LoadBadValue && it !is JsonField }
            ?.let(LegacyIds::text)
            ?.takeIf { DIGITS.matches(it) || LoadValues.uuid(it) != null }
            ?.let { prepared.user = it }

        history.changes
            .filter { LoadValues.holds(it.mapping.conditions, ::at) }
            .forEach { change -> carried(plan, change, prepared.kind, ::at)?.let(prepared.changes::add) }
    } catch (rejection: LoadRowException) {
        prepared.rejection = rejection
    }
    return prepared
}

// A value that is there and cannot be read is not a missing one.
@Suppress("ThrowsCount")
private fun kindOf(
    mapping: MappingHistory,
    value: Any?,
): AuditKind {
    if (value == null) throw LoadRowException(Codes.REQUIRED, mapping.kindColumn)
    val text =
        value.takeIf { it != LoadBadValue && it !is JsonField }?.let(LegacyIds::text)
            ?: throw LoadRowException(Codes.INVALID, mapping.kindColumn)
    return mapping.kinds[text]?.let(KINDS::get) ?: throw LoadRowException(Codes.UNKNOWN_VALUE, mapping.kindColumn)
}

// The item of one field; null when there is nothing to say of it.
private fun carried(
    plan: LoadPlan,
    change: PlanChange,
    kind: AuditKind,
    at: (String) -> Any?,
): AuditChange? {
    val path = "/" + change.mapping.field
    // What a create had before and what a delete left behind is nothing.
    val oldColumn = change.mapping.old.takeUnless { kind == AuditKind.CREATE }
    val newColumn = change.mapping.new.takeUnless { kind == AuditKind.DELETE }
    if (oldColumn == null && newColumn == null) return null
    val field = change.field ?: return AuditChange.secret(path)
    // A value that is not of the field's type says nothing that can be trusted not to be free text.
    val old = oldColumn?.let { (LoadValues.carry(plan, field, at(it)) ?: return AuditChange.secret(path)).node }
    val new = newColumn?.let { (LoadValues.carry(plan, field, at(it)) ?: return AuditChange.secret(path)).node }
    return when {
        new != null && kind == AuditKind.CREATE -> AuditChange.created(path, new)
        new != null -> AuditChange.changed(path, old, new)
        old != null -> AuditChange.removed(path, old)
        else -> null
    }
}

/** The changes of a part, prepared, each with how many rows have its key; rows with one key follow each other. */
internal fun changesOf(
    snapshot: LoadSnapshot,
    plan: LoadPlan,
    source: String,
    history: PlanHistory,
    block: (PreparedChange, Int) -> Unit,
) {
    var previous: PreparedChange? = null
    var rows = 0
    snapshot.read(history.read) { values ->
        val prepared = prepareChange(plan, source, history, values)
        if (prepared.legacyId != null && previous?.legacyId == prepared.legacyId) {
            rows++
        } else {
            previous?.let { block(it, rows) }
            previous = prepared
            rows = 1
        }
    }
    previous?.let { block(it, rows) }
}

/** The time before which a change is older than the retention period of the audit log. */
internal fun oldestKept(retention: java.time.Duration?): Instant = retention?.let { Instant.now().minus(it) } ?: Instant.MIN

/** Publishes the old changes of the loaded records. */
internal class LoadCarry(
    private val run: LoadRun,
) {
    private val context = run.context

    fun carry(snapshot: LoadSnapshot): List<LoadHistoryResult> {
        val oldest = oldestKept(run.request.historyRetention)
        return run.plan.history.map { history ->
            val result = LoadHistoryResult(history.entity, history.mapping.from)
            val batch = mutableListOf<PreparedChange>()
            changesOf(snapshot, run.plan, run.request.mapping.source, history) { change, rows ->
                run.stopIfInterrupted()
                result.read += rows
                if (rows > 1) change.rejection = LoadRowException(Codes.DUPLICATE)
                val rejection = change.rejection
                if (rejection != null) {
                    result.rejected += rows
                    run.rejected += LoadRejection(history.entity, change.legacyId, rejection.field, rejection.code)
                    LOG.log(System.Logger.Level.WARNING) {
                        "Load of the history of ${history.entity}: a change is rejected, ${rejection.code} ${rejection.field.orEmpty()}"
                    }
                } else {
                    batch += change
                    if (batch.size == run.request.batchSize) {
                        publish(history, result, batch, oldest)
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) publish(history, result, batch, oldest)
            result
        }
    }

    // The entries and the rows that say they are published are one transaction: a run that stops and goes on publishes
    // each change once.
    private fun publish(
        history: PlanHistory,
        result: LoadHistoryResult,
        changes: List<PreparedChange>,
        oldest: Instant,
    ) {
        val entity = history.entity
        val carried = "history:$entity"
        val recordKeys = changes.mapNotNull { it.recordLegacyId }.map(LegacyIds::sha256)
        val there = context.unitOfWork.run { context.store.map(carried, changes.map { checkNotNull(it.legacyKey) }) }
        val loaded = context.unitOfWork.run { context.store.map(entity, recordKeys) }
        val erased = context.unitOfWork.run { context.store.tombstones(entity, recordKeys) }
        val records = run.records(history.entry, loaded.values.map { it.newId })

        val ready = mutableListOf<Ready>()
        for (change in changes) {
            val key = change.recordLegacyId?.let(LegacyIds::sha256)
            val row = key?.let(loaded::get)
            val record = row?.let { records[it.newId] }
            when {
                change.legacyKey in there -> result.unchanged++
                key in erased -> result.erased++
                row == null -> result.notLoaded++
                record == null || record.deleted -> result.deleted++
                else -> kept(history, result, change, row.newId, oldest)?.let(ready::add)
            }
        }
        if (ready.isEmpty()) return

        val writer = history.entry.writer
        context.unitOfWork.run { outbox ->
            for (one in ready) {
                val change = one.change
                val id = one.id
                val legacyKey = checkNotNull(change.legacyKey)
                val legacyId = checkNotNull(change.legacyId)
                context.store.insert(MapRow(carried, legacyKey, legacyId, null, id, "", null, "history"), counted = true)
                checkNotNull(context.audit).recordCarried(
                    outbox,
                    writer.module,
                    writer.entity,
                    one.recordId.toString(),
                    CarriedAuditEntry(id, change.occurredAt, change.kind, run.request.mapping.source, change.user, change.changes),
                )
            }
        }
        result.written += ready.size
    }

    // A change to publish, unless it is older than the retention period.
    private fun kept(
        history: PlanHistory,
        result: LoadHistoryResult,
        change: PreparedChange,
        recordId: UUID,
        oldest: Instant,
    ): Ready? {
        val entity = history.entity
        val legacyId = checkNotNull(change.legacyId)
        if (change.occurredAt < oldest) {
            result.expired++
            run.listed += LoadListed(entity, legacyId, "expired-history")
            return null
        }
        if (change.inexactTime) run.listed += LoadListed(entity, legacyId, "inexact-time")
        return Ready(change, recordId, run.request.key.idOf(run.request.tenantId, "history:$entity", legacyId))
    }

    private class Ready(
        val change: PreparedChange,
        val recordId: UUID,
        val id: UUID,
    )
}
