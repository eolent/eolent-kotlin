package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import java.util.UUID

/** The passes around the entries: the count to confirm, the fields of `later`, and the records whose old row is gone. */
@Suppress("TooManyFunctions")
internal class LoadSecondRun(
    private val run: LoadRun,
) {
    private val context = run.context
    private val request = run.request
    private val plan = run.plan

    /** What `overwrite` and `deleteGone` would change, counted and confirmed before anything is written. */
    @Suppress("CyclomaticComplexMethod")
    fun confirm(snapshot: LoadSnapshot): LoadConfirmation {
        if (request.overwrite.isEmpty() && !request.deleteGone) return LoadConfirmation(0, 0)
        var overwritten = 0
        var deleted = 0
        var deletedLeftOut = 0
        for (entry in plan.entries) {
            val keys = HashSet<UUID>()
            val leftOut = HashSet<UUID>()
            val batch = mutableListOf<PreparedRow>()
            val overwrites = entry.writer.update != null && entry.entity in request.overwrite
            // An entry of which nothing is counted is not read for it.
            if (!overwrites && !(request.deleteGone && entry.writer.delete != null)) continue
            run.readRows(snapshot, entry, null, leftOut) { row, rows ->
                row.legacyKey?.let { keys.add(LegacyIds.shortOfKey(it)) }
                if (overwrites && whole(row, rows)) {
                    batch += row
                    if (batch.size == request.batchSize) {
                        overwritten += changedHere(entry, batch)
                        batch.clear()
                    }
                }
            }
            if (batch.isNotEmpty()) overwritten += changedHere(entry, batch)
            val deletable = deletable(entry, keys)
            deleted += deletable.size
            deletedLeftOut += deletable.count { LegacyIds.shortOfKey(it.legacyKey) in leftOut }
        }
        val counts = LoadConfirmation(overwritten, deleted, deletedLeftOut)
        if (!counts.isEmpty && request.confirm?.invoke(counts) != true) {
            throw LoadRefusedException(
                "The run would overwrite $overwritten records that were changed in the application and delete " +
                    "$deleted${counts.cases()}; it was not confirmed, and nothing was written.",
            )
        }
        return counts
    }

    // The one row of its key, and one that can be written.
    private fun whole(
        row: PreparedRow,
        rows: Int,
    ): Boolean = rows == 1 && row.rejection == null && row.legacyKey != null

    // The loaded records of these rows that a person changed since.
    private fun changedHere(
        entry: PlanEntry,
        rows: List<PreparedRow>,
    ): Int {
        val loaded = context.store.map(entry.entity, rows.map { checkNotNull(it.legacyKey) })
        val records = run.records(entry, loaded.values.map { it.newId })
        return loaded.values.count { row -> changed(records[row.newId], row) }
    }

    private fun changed(
        record: RecordState?,
        row: MapRow,
    ): Boolean {
        if (record == null || record.deleted || row.version == null) return false
        return record.version != null && record.version != row.version
    }

    // The records that are gone in the old system and that nobody changed here.
    private fun deletable(
        entry: PlanEntry,
        keys: Set<UUID>,
    ): List<MapRow> {
        if (!request.deleteGone || entry.writer.delete == null) return emptyList()
        return gone(entry, keys).chunked(request.batchSize).flatMap { chunk ->
            val records = run.records(entry, chunk.map { it.newId })
            val held = held(entry, chunk)
            chunk.filter { untouched(records[it.newId], it) && it.newId !in held }
        }
    }

    // The records that other rows were merged into: they stand for those rows too, so they are not deleted when their
    // own row is gone.
    private fun held(
        entry: PlanEntry,
        rows: List<MapRow>,
    ): Set<UUID> = context.unitOfWork.run { context.store.held(entry.entity, rows.map { it.newId }) }

    private fun untouched(
        record: RecordState?,
        row: MapRow,
    ): Boolean = row.version != null && record != null && !record.deleted && record.version == row.version

    // The map rows of the entry that no row it reads and keeps has the key of (the load specification, section 9.2). A
    // row that `where` leaves out is one of them: an old row that the old application marked as deleted is gone.
    private fun gone(
        entry: PlanEntry,
        keys: Set<UUID>,
    ): List<MapRow> {
        val prefix = "${request.mapping.source}:${entry.mapping.name}:"
        val gone = mutableListOf<MapRow>()
        context.unitOfWork.run {
            context.store.rows(entry.entity) { row ->
                // Compared here: a database may compare text without case.
                if (row.legacyId.startsWith(prefix) && LegacyIds.shortOfKey(row.legacyKey) !in keys) gone += row
            }
        }
        return gone.sortedBy { it.legacyId }
    }

    /**
     * Lists the records whose old row is gone and deletes at most [confirmed] of them. Records that refer are handled
     * before the records they refer to. Answers how many were deleted.
     */
    fun gone(
        confirmed: Int,
        results: List<LoadEntryResult>,
    ): Int {
        var deleted = 0
        for ((entry, result) in plan.entries.zip(results).asReversed()) {
            gone(entry, run.seen[entry].orEmpty()).chunked(request.batchSize).forEach { chunk ->
                deleted += goneBatch(entry, result, chunk, confirmed - deleted)
            }
        }
        return deleted
    }

    @Suppress("CyclomaticComplexMethod")
    private fun goneBatch(
        entry: PlanEntry,
        result: LoadEntryResult,
        rows: List<MapRow>,
        left: Int,
    ): Int {
        val records = run.records(entry, rows.map { it.newId })
        val delete = mutableListOf<MapRow>()
        val deletes = request.deleteGone && entry.writer.delete != null
        val held = held(entry, rows)
        for (row in rows) {
            val record = records[row.newId]
            val here = record != null && !record.deleted
            // Counted whether it is deleted now or kept; one that was deleted before is not.
            if (here) {
                if (LegacyIds.shortOfKey(row.legacyKey) in run.leftOutKeys[entry].orEmpty()) result.goneLeftOut++ else result.goneAbsent++
            }
            val free = deletes && row.newId !in held && untouched(record, row)
            if (free && delete.size < left) {
                delete += row
            } else {
                run.listed += LoadListed(entry.entity, row.legacyId, if (here) "gone" else "deleted")
            }
        }
        if (delete.isEmpty()) return 0
        val kept =
            context.unitOfWork.runBatch({ true }) { batch ->
                LoadScope.run { scope ->
                    val refused = mutableListOf<MapRow>()
                    for (row in delete) {
                        run.stopIfInterrupted()
                        try {
                            batch.item { delete(scope, entry, row) }
                        } catch (
                            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
                        ) {
                            if (!isConflict(failure) && rejection(failure) == null) throw failure
                            refused += row
                        }
                    }
                    refused
                }
            }
        kept.forEach { run.listed += LoadListed(entry.entity, it.legacyId, "gone") }
        return delete.size - kept.size
    }

    // The map row stays after the delete. A record that the application deleted is left so and listed (the load
    // specification, section 9.2): a later run lists it as `deleted`, whether its old row is still gone or has come
    // back, and never loads or deletes it again. Without the row, an old row that came back would make the record anew.
    // Only an erasure removes the row, and leaves a tombstone instead (section 9.3).
    private fun delete(
        scope: LoadScope,
        entry: PlanEntry,
        row: MapRow,
    ) {
        val further = { n: Int -> request.key.idOf(request.tenantId, entry.entity, "${row.legacyId}\ndelete", n) }
        scope.item(row.newId, exists = true, further = further) {
            scope.audited = true
            if (!untouched(run.records(entry, listOf(row.newId))[row.newId], row)) throw LoadChangedSince()
            checkNotNull(entry.writer.delete).invoke(row.newId)
            context.unitOfWork.run { }
            // A change made between the look above and the delete.
            val change = scope.changed[row.newId]
            if (change != null && change.from != row.version) throw LoadChangedSince()
            run.follow(scope)
        }
    }

    /** The second pass of an entry with `later`: every row that waits for it gets its fields. */
    fun later(
        snapshot: LoadSnapshot,
        entry: PlanEntry,
    ) {
        val batch = mutableListOf<PreparedRow>()
        run.readRows(snapshot, entry, null) { row, rows ->
            if (whole(row, rows)) {
                batch += row
                if (batch.size == request.batchSize) {
                    laterBatch(entry, batch)
                    batch.clear()
                }
            }
        }
        if (batch.isNotEmpty()) laterBatch(entry, batch)
    }

    private class Waiting(
        val row: PreparedRow,
        val known: MapRow,
    )

    // A row that changed, or whose record a person changed, was listed by the first pass.
    private fun waiting(
        entry: PlanEntry,
        rows: List<PreparedRow>,
    ): List<Waiting> {
        val map = context.store.map(entry.entity, rows.map { checkNotNull(it.legacyKey) })
        val records = run.records(entry, map.values.map { it.newId })
        return rows.mapNotNull { row ->
            val known = map[row.legacyKey] ?: return@mapNotNull null
            val record = records[known.newId]
            val waits = known.state == "pending" && known.hash == row.hash
            val kept = record != null && !record.deleted && record.version == known.version
            if (waits && kept) Waiting(row, known) else null
        }
    }

    // Fills what has a target. A row whose references still have none waits on, and its record is not written again for
    // nothing.
    private fun ready(
        entry: PlanEntry,
        waiting: List<Waiting>,
    ): List<Waiting> {
        val ids = run.targets(waiting.map { it.row })
        return waiting.filter { one ->
            val row = one.row
            var missing = false
            for (reference in row.references) {
                val name = reference.first.name
                val id = run.target(ids, reference)
                if (id != null) {
                    row.values[name] = id
                } else if (name in entry.mapping.later) {
                    row.values[name] = null
                    row.marks += "unresolved" to name
                } else {
                    missing = true
                }
            }
            val unresolved = row.marks.filter { it.first == "unresolved" }.toSet()
            val open =
                context.store
                    .marks(entry.entity, one.known.newId)
                    .filter { it.first == "unresolved" }
                    .toSet()
            !missing && (unresolved.isEmpty() || unresolved != open)
        }
    }

    private fun laterBatch(
        entry: PlanEntry,
        rows: List<PreparedRow>,
    ) {
        val waiting = waiting(entry, rows)
        if (waiting.isEmpty()) return
        val ready = ready(entry, waiting)
        if (ready.isEmpty()) return
        // Why each row that was not written was not: a rejection, or null for a record that a person changed meanwhile.
        val failed =
            context.unitOfWork.runBatch({ true }) { batch ->
                LoadScope.run { scope ->
                    val refused = HashMap<PreparedRow, LoadRowException?>()
                    for (one in ready) {
                        run.stopIfInterrupted()
                        try {
                            batch.item { fill(scope, entry, one) }
                        } catch (
                            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
                        ) {
                            refused[one.row] = if (isConflict(failure)) null else rejection(failure) ?: throw failure
                        }
                    }
                    refused
                }
            }
        ready.forEach { report(entry, it.row, failed) }
    }

    private fun fill(
        scope: LoadScope,
        entry: PlanEntry,
        one: Waiting,
    ) {
        val row = one.row
        val id = one.known.newId
        run.writeRecord(scope, entry, row, id, one.known.version, audited = false) { record, version ->
            // The marks of the first pass stay; this pass adds its own, and a reference that has its target now loses its mark.
            val had = context.store.marks(entry.entity, id)
            val unresolved = row.marks.filter { it.first == "unresolved" }
            context.store.insertMarks(entry.entity, id, (unresolved + record.marks).distinct().filter { it !in had })
            had.filter { it.first == "unresolved" && it !in unresolved }.forEach { context.store.deleteMark(entry.entity, id, it) }
            run.follow(scope)
            // A reference without a target waits for a run that brings it.
            val state = if (unresolved.isEmpty()) "created" else "pending"
            context.store.finished(entry.entity, checkNotNull(row.legacyKey), version, state)
        }
    }

    private fun report(
        entry: PlanEntry,
        row: PreparedRow,
        failed: Map<PreparedRow, LoadRowException?>,
    ) {
        val legacyId = checkNotNull(row.legacyId)
        val id = run.idOf(entry, legacyId)
        val rejection = failed[row]
        when {
            row !in failed -> {
                run.marked +=
                    row.marks
                        .filter { it.first == "unresolved" }
                        .map { LoadMarked(entry.entity, legacyId, id, it.second, it.first) }
            }

            // Counted by the first pass; the row waits, and the next run finds the record changed.
            rejection == null -> {
                run.listed += LoadListed(entry.entity, legacyId, "kept", conflict = true)
            }

            // The record is there without the field, and the row waits for the next run.
            else -> {
                run.rejected += LoadRejection(entry.entity, legacyId, rejection.field, rejection.code)
                LOG.log(System.Logger.Level.WARNING) {
                    "Load of ${entry.entity}: a row is rejected, ${rejection.code} ${rejection.field.orEmpty()}, record $id"
                }
            }
        }
    }
}
