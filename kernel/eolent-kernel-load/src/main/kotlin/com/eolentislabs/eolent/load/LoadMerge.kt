package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.loading.LoadRowException
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.util.UUID

/** A group of the merge file with confirmed and unconfirmed rows: it is not merged until a person confirms every one. */
public data class LoadUnconfirmedGroup(
    val entity: String,
    val group: String,
    val confirmed: Int,
    val unconfirmed: Int,
)

/** What a search for duplicates needs. */
public class LoadDuplicatesRequest(
    /** The mapping; its `merge` says by what rows are one thing. */
    public val mapping: LoadMapping,
    /** The old system. */
    public val source: LoadSource,
    /** The tenant the load is for. */
    public val tenantId: UUID,
    /** The path of `load/merge.csv`. It holds personal data: keep it out of version control. */
    public val mergeFile: Path,
    /** Counts the groups and writes no file. */
    public val dryRun: Boolean = false,
)

/** What a search for duplicates left in the file. */
public data class LoadDuplicatesResult(
    /** The groups. */
    val groups: Int,
    /** The groups that will not be merged until a person confirms every line of theirs. */
    val unconfirmed: Int,
)

/** One line of `load/merge.csv`: a row that may be one thing with the others of its group. */
internal data class MergeLine(
    val entity: String,
    val group: String,
    val legacyId: String,
    val survivor: String,
    val confirmed: String,
    val name: String = "",
) {
    val isSurvivor: Boolean get() = yes(survivor)

    val isConfirmed: Boolean get() = yes(confirmed)

    private fun yes(value: String): Boolean = value.trim().equals("yes", ignoreCase = true)
}

/**
 * `load/merge.csv`: the groups of rows that may be one thing, one line per row. A person says which row survives and
 * confirms. It names old rows and what a person knows them by, so only its owner can read it. The name is there to be
 * read by that person and by nothing else: it is never written to the tables of the load, a log or the report.
 */
internal object LoadMergeFile {
    private val HEADER = listOf("entity", "group", "legacyId", "survivor", "confirmed", "name")

    fun read(path: Path): MutableList<MergeLine> {
        if (!Files.exists(path)) return mutableListOf()
        val records = LoadCsv.parse(Files.readString(path))
        // A file without the column of names is as good as one with it.
        val columns = records.firstOrNull()?.size ?: 0
        val named = columns in HEADER.size - 1..HEADER.size && records.first() == HEADER.take(columns)
        if (!named || records.any { it.size != columns }) {
            throw LoadRefusedException(
                "The merge file does not have the columns \"${HEADER.joinToString(",")}\" in every line; it is left as it is.",
            )
        }
        val lines =
            records
                .drop(1)
                .map { record -> record.map(LoadCsv::unguard) }
                .map { MergeLine(it[0], it[1], it[2], it[3], it[4], it.getOrElse(HEADER.size - 1) { "" }) }
        if (lines.distinctBy { it.entity to it.legacyId }.size != lines.size) {
            throw LoadRefusedException("The merge file has a row in two lines; it is left as it is.")
        }
        return lines.toMutableList()
    }

    fun write(
        path: Path,
        lines: List<MergeLine>,
    ) {
        val text = StringBuilder(LoadCsv.line(HEADER))
        for (line in lines) {
            val values = listOf(line.entity, line.group, line.legacyId, line.survivor, line.confirmed, line.name)
            text.append(LoadCsv.line(values.map(LoadCsv::guard)))
        }
        LoadFiles.write(path, text.toString())
    }

    /** The groups that a person has begun to confirm and that are not merged for the lines that are not confirmed yet. */
    fun unfinished(lines: List<MergeLine>): List<LoadUnconfirmedGroup> =
        lines
            .groupBy { it.entity to it.group }
            .filter { group -> group.value.any { it.isConfirmed } && group.value.any { !it.isConfirmed } }
            .map { (key, group) ->
                LoadUnconfirmedGroup(key.first, key.second, group.count { it.isConfirmed }, group.count { !it.isConfirmed })
            }

    /** The merged rows of the confirmed groups, as entity and legacy identifier, each with the survivor of its group. */
    fun confirmed(lines: List<MergeLine>): Map<Pair<String, String>, String> {
        val into = LinkedHashMap<Pair<String, String>, String>()
        val complete = lines.groupBy { it.entity to it.group }.filter { group -> group.value.all { it.isConfirmed } }
        for ((key, group) in complete) {
            val survivors = group.filter { it.isSurvivor }
            if (survivors.size != 1) {
                throw LoadRefusedException(
                    "The group \"${key.second}\" of ${key.first} in the merge file is confirmed and has ${survivors.size} " +
                        "survivors; it needs exactly one.",
                )
            }
            group.filter { !it.isSurvivor }.forEach { into[it.entity to it.legacyId] = survivors[0].legacyId }
        }
        return into
    }
}

/** Groups the old rows that the `merge` rules take for one thing and writes them to the merge file (section 10). */
internal class LoadDuplicates(
    private val request: LoadDuplicatesRequest,
    private val plan: LoadPlan,
) {
    private val source = request.mapping.source

    fun find(): LoadDuplicatesResult {
        val lines = LoadMergeFile.read(request.mergeFile)
        request.source.open().use { snapshot ->
            for (rule in request.mapping.merge) {
                val alike = LinkedHashMap<String, LinkedHashSet<String>>()
                val names = HashMap<String, String>()
                for (entry in plan.entries.filter { it.entity == rule.entity }) {
                    snapshot.read(entry.read) { row ->
                        if (!LoadValues.keeps(entry, row)) return@read
                        val prepared = LoadValues.prepare(plan, source, entry, row)
                        val legacyId = prepared.legacyId
                        if (legacyId == null || prepared.rejection != null) return@read
                        val like = alike(rule, prepared) ?: return@read
                        // Rows of one key are one row, which the run rejects.
                        if (alike.getOrPut(like) { LinkedHashSet() }.add(legacyId)) names[legacyId] = nameOf(rule, prepared)
                    }
                }
                join(lines, rule.entity, alike.values.filter { it.size > 1 }, names)
            }
        }
        val groups = lines.groupBy { it.entity to it.group }
        if (!request.dryRun) LoadMergeFile.write(request.mergeFile, groups.values.flatten())
        return LoadDuplicatesResult(groups.size, groups.values.count { group -> !group.all { it.isConfirmed } })
    }

    // What two rows share when the rule takes them for one; null when a value of the rule is missing, which makes no
    // two rows alike.
    private fun alike(
        rule: MappingMerge,
        row: PreparedRow,
    ): String? {
        val parts =
            rule.by.map { by ->
                var text = value(row, by.field)
                if (text != null && by.compare == "lowerCase") {
                    text = text.lowercase()
                } else if (text != null && by.compare == "lettersAndDigits") {
                    text = Normalizer.normalize(text, Normalizer.Form.NFC).filter(Char::isLetterOrDigit).lowercase()
                }
                text?.takeIf { it.isNotEmpty() } ?: return null
            }
        return MAPPER.writeValueAsString(parts)
    }

    // What a person knows the row by: its name, else what the rule compares.
    private fun nameOf(
        rule: MappingMerge,
        row: PreparedRow,
    ): String = shown(row.values["name"])?.takeIf { it.isNotEmpty() } ?: rule.by.joinToString(" ") { value(row, it.field).orEmpty() }

    private fun value(
        row: PreparedRow,
        field: String,
    ): String? = row.references.firstOrNull { it.first.name == field }?.second ?: shown(row.values[field])

    private fun shown(value: Any?): String? =
        when (value) {
            null -> null
            is BigDecimal -> value.toPlainString()
            is Enum<*> -> value.name
            else -> value.toString()
        }

    // Puts the groups found into the file. What a line says is never changed, only an empty name is filled in; a row
    // that joins it is not confirmed.
    private fun join(
        lines: MutableList<MergeLine>,
        entity: String,
        found: List<Collection<String>>,
        names: Map<String, String>,
    ) {
        lines.replaceAll { line ->
            val now = if (line.entity == entity && line.name.isEmpty()) names[line.legacyId] else null
            if (now == null) line else line.copy(name = now)
        }
        val there = lines.filter { it.entity == entity }.associate { it.legacyId to it.group }
        val taken = lines.filter { it.entity == entity }.map { it.group }.toSet()
        var next = 1
        for (ids in found) {
            var group = ids.firstNotNullOfOrNull { there[it] }
            val isNew = group == null
            while (group == null) {
                group = "g${next++}".takeUnless { it in taken }
            }
            ids.filter { it !in there }.forEachIndexed { at, id ->
                lines += MergeLine(entity, group, id, if (isNew && at == 0) "yes" else "no", "", names[id].orEmpty())
            }
        }
    }

    private companion object {
        val MAPPER = JsonMapper()
    }
}

/** The merges of one run: which rows are merged into which, and their places in the load map. */
internal class LoadMerges(
    private val run: LoadRun,
) {
    private val context = run.context
    private val request = run.request
    private val plan = run.plan

    /** The merged rows and the survivor of each: those a person confirmed and those an earlier run merged. */
    val into = HashMap<Pair<String, String>, String>()

    // The row of each survivor, to compare the rows merged into it with.
    private val survivors = HashMap<Pair<String, String>, PreparedRow?>()
    private val merging = mutableListOf<Merging>()

    var unfinished: List<LoadUnconfirmedGroup> = emptyList()
        private set

    private class Merging(
        val entry: PlanEntry,
        val row: PreparedRow,
        val result: LoadEntryResult,
    )

    fun plan() {
        val lines = request.mergeFile?.let(LoadMergeFile::read).orEmpty()
        unfinished = LoadMergeFile.unfinished(lines)
        val confirmed = LoadMergeFile.confirmed(lines)
        val entities = plan.entries.map { it.entity }.distinct()
        confirmed.keys.firstOrNull { it.first !in entities }?.let {
            throw LoadRefusedException("The merge file names ${it.first}, which the mapping does not write.")
        }
        val prefix = "${request.mapping.source}:"
        for (entity in entities) {
            // Only the rows that the file names and those that are merged: not the whole map of the entity.
            val map = named(entity, confirmed, prefix)
            for ((key, survivor) in confirmed.filter { it.key.first == entity }) {
                val apart = map[key.second]
                if (apart != null && apart.state != MERGED) {
                    // It has a record of its own, so it stays a row of its own; the two are never made one.
                    if (map[survivor]?.newId != apart.newId) run.listed += LoadListed(entity, key.second, "merge-refused")
                    continue
                }
                into[key] = survivor
            }
            stayMerged(entity, prefix)
        }
        into.forEach { (key, survivor) -> survivors[key.first to survivor] = null }
    }

    private fun named(
        entity: String,
        confirmed: Map<Pair<String, String>, String>,
        prefix: String,
    ): Map<String, MapRow> {
        val keys =
            confirmed
                .filter { it.key.first == entity }
                .flatMap { listOf(it.key.second, it.value) }
                .filter { it.startsWith(prefix) }
                .map(LegacyIds::sha256)
        return context.unitOfWork.run {
            context.store
                .map(entity, keys)
                .values
                .associateBy { it.legacyId }
        }
    }

    // What is merged stays merged, whatever the file says now. Page by page: the merged rows are as many as the old
    // data has duplicates.
    private fun stayMerged(
        entity: String,
        prefix: String,
    ) {
        var after = ""
        do {
            val page = context.unitOfWork.run { context.store.mergedPage(entity, prefix, after, request.batchSize) }
            val already = page.filter { it.legacyId.startsWith(prefix) }
            val creators =
                context.unitOfWork
                    .run { context.store.byRecords(entity, already.map { it.newId }) }
                    .filter { it.state != MERGED && it.legacyId.startsWith(prefix) }
                    .groupBy { it.newId }
                    .mapValues { rows -> rows.value.minOf { it.legacyId } }
            already.forEach { row -> creators[row.newId]?.let { into[entity to row.legacyId] = it } }
            after = page.lastOrNull()?.legacyKey ?: after
        } while (page.size == request.batchSize)
    }

    /** Takes note of a row that was read; true for a merged row, which is written after the rows of its entity. */
    fun takes(
        entry: PlanEntry,
        result: LoadEntryResult,
        row: PreparedRow,
        rows: Int,
    ): Boolean {
        val key = entry.entity to (row.legacyId ?: return false)
        // A row that cannot be loaded is rejected as any other, not merged.
        if (rows == 1 && key in into && row.rejection == null) {
            merging += Merging(entry, row, result)
            return true
        }
        if (key in survivors) survivors[key] = row
        return false
    }

    /** The merged rows of an entity get the record of their survivor in the map, so that the key of each is kept. */
    fun merge(entity: String) {
        for (chunk in merging.filter { it.entry.entity == entity }.chunked(request.batchSize)) {
            context.unitOfWork.run { write(entity, chunk) }
        }
        // Written rows are not held while the other entities load.
        merging.removeAll { it.entry.entity == entity }
    }

    private fun write(
        entity: String,
        chunk: List<Merging>,
    ) {
        val keys =
            chunk.flatMap {
                listOf(checkNotNull(it.row.legacyKey), LegacyIds.sha256(into.getValue(entity to checkNotNull(it.row.legacyId))))
            }
        val map = context.store.map(entity, keys).toMutableMap()
        val erased = context.store.erasedRecords(entity, keys).toMutableMap()
        chunk.forEach { write(entity, it, map, erased) }
    }

    private fun write(
        entity: String,
        one: Merging,
        map: Map<String, MapRow>,
        erased: MutableMap<String, UUID?>,
    ) {
        val row = one.row
        val key = checkNotNull(row.legacyKey)
        val legacyId = checkNotNull(row.legacyId)
        val survivor = into.getValue(entity to legacyId)
        val survivorKey = LegacyIds.sha256(survivor)
        if (key in erased || survivorKey in erased) {
            // A row that is the same as an erased one is erased too.
            if (key !in erased) {
                val left = erased[survivorKey]
                context.store.insertTombstone(entity, key, left)
                erased[key] = left
            }
            one.result.erased++
            run.listed += LoadListed(entity, legacyId, "erased")
            return
        }
        if (key !in map) {
            val target = map[survivorKey]
            if (target == null) {
                run.reject(one.entry, one.result, row, LoadRowException(Codes.UNKNOWN_VALUE))
                return
            }
            // It made no record, so the audit entry of the load does not count it.
            context.store.insert(MapRow(entity, key, legacyId, row.fullKey, target.newId, row.hash, null, MERGED), counted = true)
        }
        one.result.merged++
        val kept = survivors[entity to survivor]
        if (kept != null && differs(row, kept)) run.listed += LoadListed(entity, legacyId, "merge-difference")
    }

    // Whether a field that both rows map holds something else in the merged row than in its survivor.
    private fun differs(
        merged: PreparedRow,
        survivor: PreparedRow,
    ): Boolean {
        fun target(
            row: PreparedRow,
            field: String,
        ): String? =
            row.references.firstOrNull { it.first.name == field }?.let {
                val entity = checkNotNull(it.first.target).entity
                into[entity to it.second] ?: it.second
            }
        return merged.values.any { (name, value) -> value != null && name in survivor.values && !same(value, survivor.values[name]) } ||
            merged.references.any { target(survivor, it.first.name) != target(merged, it.first.name) }
    }

    private fun same(
        one: Any,
        other: Any?,
    ): Boolean =
        when {
            one is BigDecimal && other is BigDecimal -> one.compareTo(other) == 0
            one is ByteArray && other is ByteArray -> one.contentEquals(other)
            else -> one == other
        }

    private companion object {
        const val MERGED = "merged"
    }
}
