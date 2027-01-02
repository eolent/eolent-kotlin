package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.kernel.loading.LoadRowException
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** What a plan looks at. */
public class LoadPlanRequest(
    public val mapping: LoadMapping,
    /** The old system. */
    public val source: LoadSource,
    /** The tenant the load is for. */
    public val tenantId: UUID,
    /** The path of `load/users.csv`: it is read, never written. */
    public val usersFile: Path? = null,
    /** The path of `load/merge.csv`: its confirmed groups are counted as merged. */
    public val mergeFile: Path? = null,
    /** The load key when there is one; a plan makes no record, so it does not need it. */
    public val key: LoadKey? = null,
    /** As [LoadRequest.historyRetention]. */
    public val historyRetention: java.time.Duration? = null,
    /** As [LoadRequest.mappingFolder]. */
    public val mappingFolder: Path? = null,
)

/** What one part of `files` would read: how many paths, how many without a file and how many outside the folder. */
public data class LoadPlanFiles(
    val entity: String,
    val from: String,
    val read: Int,
    val missing: Int,
    val outside: Int,
)

/** What one part of `history` would carry. */
public data class LoadPlanHistory(
    val entity: String,
    val from: String,
    val read: Int,
    val rejected: Int,
    val expired: Int,
    /** The fields whose values would be in the audit log. */
    val values: List<String>,
    /** The fields of which the log would only say that they changed. */
    val redacted: List<String>,
)

/** What one entry would read. */
public data class LoadPlanEntry(
    val entity: String,
    val table: String,
    val read: Int,
    val leftOut: Int,
    val merged: Int,
    val rejected: Int,
    /**
     * How many of the rejected rows are rejected only because a row that they refer to is. A reference to a row of the
     * same entity that comes further down in the old data is not counted: that row has not been judged yet.
     */
    val forReferred: Int = 0,
)

/** Records that would be loaded with a mark that the values alone give. Marks of a module's rules appear in a run. */
public data class LoadPlanMark(
    val entity: String,
    val field: String,
    val code: String,
    val count: Int,
)

/**
 * What a run would do, as far as the old data, the mapping and the application's model say (hub `spec/load.md`
 * section 1), with the unique values that the database and the writers declare. What only the module and the database can
 * tell, such as a business rule, shows in a run. It names old rows, which can be personal data.
 */
public class LoadPlanReport internal constructor(
    /** Per entry, in the order of loading. */
    public val entries: List<LoadPlanEntry>,
    /** The rows that would not be written. */
    public val rejected: List<LoadRejection>,
    /** Other things to look at. */
    public val listed: List<LoadListed>,
    /** The marks. */
    public val marked: List<LoadPlanMark>,
    /** The entities whose manifest does not declare `import`: creating their records may call an outside service. */
    public val noImport: List<String>,
    /** The groups of the merge file with rows that are not confirmed. */
    public val unconfirmedGroups: List<LoadUnconfirmedGroup>,
    /** Whether the user of the source can write it. */
    public val sourceUserCanWrite: Boolean,
    /** Whether the mapping declares no checks of its own. */
    public val noChecks: Boolean,
    /** Why a run would be refused as a whole, beyond the mapping itself. */
    public val problems: List<String>,
    /** The rows that hold one value of which only one record may. */
    public val repeated: List<LoadPlanRepeat>,
    /** Per part of `history`. */
    public val history: List<LoadPlanHistory> = emptyList(),
    /** Per part of `files`. */
    public val files: List<LoadPlanFiles> = emptyList(),
) {
    /** Without any value or identifier of an old record. */
    override fun toString(): String = "load plan: ${entries.size} entries, ${problems.size} problems"
}

// A reference whose row is not there yet: the run fills it after every record is written.
private class Waiting(
    val entity: String,
    val field: String,
    val target: String,
    val row: UUID,
)

/** Reads and transforms the old data and says what a run would do with it. It writes nothing. */
@Suppress("TooManyFunctions")
internal class LoadLook(
    private val context: LoadContext,
    private val request: LoadPlanRequest,
    private val plan: LoadPlan,
) {
    private val source = request.mapping.source
    private val rejected = mutableListOf<LoadRejection>()
    private val listed = mutableListOf<LoadListed>()
    private val marks = LinkedHashMap<Triple<String, String, String>, Int>()
    private val problems = mutableListOf<String>()
    private val waiting = mutableListOf<Waiting>()

    // The rows that would have a record, per entity: those of this plan and those the database has.
    private val there = HashMap<String, HashSet<UUID>>()
    private val made = HashMap<String, HashMap<UUID, UUID>>()
    private val refusedRows = HashMap<String, HashSet<UUID>>()
    private val repeated = mutableListOf<LoadPlanRepeat>()
    private val unmatched = HashSet<String>()
    private var users: Map<String, UUID?> = emptyMap()
    private var into: Map<Pair<String, String>, String> = emptyMap()

    fun look(): LoadPlanReport {
        val lines = request.mergeFile?.let(LoadMergeFile::read).orEmpty()
        into = LoadMergeFile.confirmed(lines)
        for (entity in plan.entries.map { it.entity }.distinct()) {
            val here = HashMap<UUID, UUID>()
            context.unitOfWork.run { context.store.rows(entity) { here[LegacyIds.short(it.legacyId)] = it.newId } }
            there[entity] = HashSet(here.keys)
            made[entity] = here
            refusedRows[entity] = HashSet()
        }
        return request.source.open().use { snapshot ->
            val canWrite = snapshot.canWrite(plan.tables())
            resolveUsers(snapshot)
            numbers(snapshot)
            val entries = plan.entries.map { entry(snapshot, it) }
            val history = plan.history.map { history(snapshot, it) }
            problems += PlanFiles.missing(context.files, plan.files, request.mappingFolder)
            val files = plan.files.map { files(snapshot, it) }
            waiting
                .filter { it.row !in there.getValue(it.target) }
                .forEach { mark(it.entity, it.field, "unresolved") }
            LoadPlanReport(
                entries,
                rejected,
                listed,
                marks.map { (key, count) -> LoadPlanMark(key.first, key.second, key.third, count) },
                noImport(),
                LoadMergeFile.unfinished(lines),
                canWrite,
                request.mapping.checks.isEmpty(),
                problems,
                repeated,
                history,
                files,
            )
        }
    }

    private fun history(
        snapshot: LoadSnapshot,
        history: PlanHistory,
    ): LoadPlanHistory {
        val oldest = oldestKept(request.historyRetention)
        var read = 0
        var unreadable = 0
        var expired = 0
        changesOf(snapshot, plan, source, history) { change, rows ->
            read += rows
            if (rows > 1) change.rejection = LoadRowException(Codes.DUPLICATE)
            val rejection = change.rejection
            if (rejection != null) {
                unreadable += rows
                rejected += LoadRejection(history.entity, change.legacyId, rejection.field, rejection.code)
            } else if (change.occurredAt < oldest) {
                expired++
            }
        }
        val (values, redacted) = history.changes.partition { it.field != null }
        return LoadPlanHistory(
            history.entity,
            history.mapping.from,
            read,
            unreadable,
            expired,
            values.map { it.mapping.field }.distinct(),
            redacted.map { it.mapping.field }.distinct(),
        )
    }

    private fun files(
        snapshot: LoadSnapshot,
        part: PlanFiles,
    ): LoadPlanFiles {
        val root = LoadFolder.root(request.mappingFolder, part.mapping.folder)
        var read = 0
        var missing = 0
        var outside = 0
        snapshot.read(part.read) { values ->
            // The path is read as the run reads it.
            val path =
                try {
                    LoadValues.key(listOf(values[part.columns.getValue(part.mapping.path)]))?.single()
                } catch (rejection: LoadRowException) {
                    rejected += LoadRejection(part.entity, null, rejection.field, rejection.code)
                    null
                }
            if (path != null) {
                read++
                val found = LoadFolder.resolve(root, path)
                if (found == null) {
                    outside++
                } else if (!Files.isRegularFile(found)) {
                    missing++
                }
            }
        }
        return LoadPlanFiles(part.entity, part.mapping.from, read, missing, outside)
    }

    private fun resolveUsers(snapshot: LoadSnapshot) {
        val mapped = request.mapping.users ?: return
        val file = request.usersFile ?: return
        val directory = context.users ?: return
        users = LoadUsers.resolve(snapshot, mapped, request.mapping.secretColumns, file, directory, write = false)
    }

    // What would make a run refuse its numbers, found without raising any series.
    private fun numbers(snapshot: LoadSnapshot) {
        // A key of no consequence: it only names the records that a refusal mentions.
        val key = request.key ?: LoadKey.random()
        val numbers = LoadSeriesNumbers(context, request.mapping.source, request.tenantId, key, plan, users, into)
        try {
            val highest = numbers.check(snapshot, listed)
            LoadSeriesNumbers.whyNotRaised(context, highest)?.let { problems += it }
        } catch (refused: LoadRefusedException) {
            problems += checkNotNull(refused.message)
        }
    }

    private fun entry(
        snapshot: LoadSnapshot,
        entry: PlanEntry,
    ): LoadPlanEntry {
        val counts = LoadEntryResult(entry.entity, entry.mapping.name)
        var merged = 0
        var refused = 0
        var behind = 0
        val unique = context.unitOfWork.run { PlanUnique.read(context.records, entry, made.getValue(entry.entity)) }
        // A row is there for the entries after its own; a reference to a row of the same entry needs "later".
        val added = mutableListOf<UUID>()
        rowsOf(snapshot, plan, source, entry, users, counts) { row, rows ->
            val legacyId = row.legacyId
            if (legacyId != null && rows == 1 && (entry.entity to legacyId) in into) {
                merged++
                return@rowsOf
            }
            if (rows > 1) row.rejection = LoadRowException(Codes.DUPLICATE)
            val values =
                unique.values(row) { field, target ->
                    val entity = checkNotNull(field.target).entity
                    val wanted = LegacyIds.short(into[entity to target] ?: target)
                    wanted to made.getValue(entity)[wanted]
                }
            val (later, onlyBehind) = judge(entry, row, unique, values)
            val rejection = row.rejection
            if (rejection != null) {
                refused += rows
                if (onlyBehind) behind += rows
                if (legacyId != null) refusedRows.getValue(entry.entity) += LegacyIds.short(legacyId)
                rejected += LoadRejection(entry.entity, legacyId, rejection.field, rejection.code)
                return@rowsOf
            }
            added += LegacyIds.short(checkNotNull(legacyId))
            waiting += later
            notice(entry, row, legacyId)
        }
        there.getValue(entry.entity) += added
        repeated += unique.repeats(entry.entity)
        return LoadPlanEntry(entry.entity, entry.mapping.name, counts.read, counts.leftOut, merged, refused, behind)
    }

    // Sets the rejection of the row, and says whether it has one only because a row that it refers to is refused.
    private fun judge(
        entry: PlanEntry,
        row: PreparedRow,
        unique: PlanUnique,
        values: List<String?>,
    ): Pair<List<Waiting>, Boolean> {
        // A cause that the row has by itself, and a reference to a row that is refused.
        var otherCause = row.rejection != null
        var behindRow = false
        val later = references(entry, row) { refusedOne -> if (refusedOne) behindRow = true else otherCause = true }
        val own = tried(entry, row)
        val legacyId = row.legacyId
        // Only because of that row: nothing else would refuse this one.
        val onlyBehind = behindRow && !otherCause && own == null && legacyId != null && !unique.taken(values, legacyId)
        row.rejection = row.rejection ?: own
        if (row.rejection == null && legacyId != null) {
            unique.claim(values, legacyId)?.let { (code, field) -> row.rejection = LoadRowException(code, field) }
        }
        return later to onlyBehind
    }

    // Rejects a reference that no row would have a record for, and answers those of "later", which are counted when all
    // rows are read: the run fills them after every record is written, so a row further down is found too.
    private fun references(
        entry: PlanEntry,
        row: PreparedRow,
        missing: (Boolean) -> Unit,
    ): List<Waiting> {
        val later = mutableListOf<Waiting>()
        for ((field, target) in row.references) {
            val entity = checkNotNull(field.target).entity
            val wanted = LegacyIds.short(into[entity to target] ?: target)
            if (wanted in there.getValue(entity)) continue
            if (field.name in entry.mapping.later) {
                later += Waiting(entry.entity, field.name, entity, wanted)
            } else {
                missing(wanted in refusedRows.getValue(entity))
                row.rejection = row.rejection ?: LoadRowException(Codes.UNKNOWN_VALUE, field.name)
            }
        }
        return later
    }

    // What the request and the writer's own validation say of the row; the ids of its references are not known yet.
    private fun tried(
        entry: PlanEntry,
        row: PreparedRow,
    ): LoadRowException? =
        try {
            row.references.forEach { (field, _) -> row.values[field.name] = UUID.randomUUID() }
            entry.writer.look(bind(entry, row))
            null
        } catch (
            @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
        ) {
            rejection(failure) ?: throw failure
        }

    private fun notice(
        entry: PlanEntry,
        row: PreparedRow,
        legacyId: String,
    ) {
        row.marks.forEach { (code, field) -> mark(entry.entity, field, code) }
        if (row.inexactTime) listed += LoadListed(entry.entity, legacyId, "inexact-time")
        for (user in row.unmatchedUsers.filter(unmatched::add)) {
            val from = checkNotNull(request.mapping.users).from
            listed += LoadListed(from, LegacyIds.of(source, from, listOf(user)).value, "unmatched-user")
        }
    }

    private fun mark(
        entity: String,
        field: String,
        code: String,
    ) {
        marks.merge(Triple(entity, field, code), 1, Int::plus)
    }

    private fun noImport(): List<String> =
        plan.entries
            .filter { entry ->
                val entities =
                    context.modules
                        .find(entry.writer.module)
                        ?.entities
                        .orEmpty()
                val declared = entities.firstOrNull { it.name == entry.writer.entity }
                // A line declares no "import": it takes it from its record.
                val record = declared?.linesOf?.substringAfterLast('.')
                (entities.firstOrNull { it.name == record } ?: declared)?.import == false
            }.map { it.entity }
            .distinct()
}
