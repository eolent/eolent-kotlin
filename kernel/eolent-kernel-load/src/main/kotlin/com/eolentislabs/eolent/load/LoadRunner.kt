package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.loading.LoadFileAdder
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.loading.RecordChange
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.BatchesWithoutSavepoints
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.UnitOfWorkBatch
import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import jakarta.persistence.OptimisticLockException
import org.hibernate.StaleStateException
import java.lang.reflect.InvocationTargetException
import java.math.BigDecimal
import java.nio.file.Path
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource
import kotlin.reflect.full.primaryConstructor

/** What one run loads. */
public class LoadRequest(
    public val mapping: LoadMapping,
    /** The old system. */
    public val source: LoadSource,
    /** The one tenant the run writes into. */
    public val tenantId: UUID,
    public val key: LoadKey,
    /** The rows of one transaction. */
    public val batchSize: Int = 500,
    /**
     * The users file (section 11.1), needed when the mapping has `users`. It is written by the run, a person completes it,
     * and the next run keeps what they wrote. It holds personal data: keep it out of version control.
     */
    public val usersFile: Path? = null,
    /**
     * The entities whose records that a person changed are overwritten by their old rows, whether or not the old row
     * changed since (section 9.2), each as `Module.Entity`.
     */
    public val overwrite: Set<String> = emptySet(),
    /** Whether a record whose old row is gone is deleted with the entity's delete, when nobody changed it since the load. */
    public val deleteGone: Boolean = false,
    /**
     * Asked before anything is written when [overwrite] or [deleteGone] would change a record: true goes on, with at most
     * the numbers it was given. A run that would change one and has no confirmation is refused. A command line asks the
     * person here, and never answers for them.
     */
    public val confirm: ((LoadConfirmation) -> Boolean)? = null,
    /** A run on a closed load is refused without it (section 9.5); with it the load is open again. */
    public val reopen: Boolean = false,
    /**
     * The path of `load/merge.csv`, which [LoadRunner.duplicates] writes and a person completes: its confirmed groups are
     * merged. Null, or no such file, merges nothing new.
     */
    public val mergeFile: Path? = null,
    /**
     * The retention of the audit log of the deployment (section 7.2): an old change older than this is not carried. Null
     * when the log keeps everything.
     */
    public val historyRetention: java.time.Duration? = null,
    /** The folder of the mapping file: a relative folder of `files` starts here. Null is the working directory. */
    public val mappingFolder: Path? = null,
) {
    init {
        require(batchSize >= 1) { "A batch has at least one row." }
    }
}

/** What one close closes. */
public class LoadCloseRequest(
    /** The mapping of the last check. */
    public val mapping: LoadMapping,
    public val tenantId: UUID,
    /** Only says whether the load can be closed: nothing is asked and nothing is changed. */
    public val dryRun: Boolean = false,
    /** Asked before anything is changed: true closes. A command line asks the person here, and never answers for them. */
    public val confirm: () -> Boolean,
)

/**
 * Runs a load (hub `spec/load.md`). Rows are written in batches, each one transaction with their map rows, and a rejected
 * row is undone alone. After a stop or a crash the same request goes on: a row whose map row has the same hash is not
 * written again, and the ids are the same because they are derived. The log holds entity names, new ids, codes and
 * counts only.
 */
public class LoadRunner internal constructor(
    private val context: LoadContext,
) {
    /**
     * Runs the load. A [LoadRefusedException] says that the mapping, the key, the tenant or the source does not allow it;
     * a [LoadFailedException] that the run stopped, and the same request goes on. An interrupt of the thread stops the
     * run between two rows with [InterruptedException].
     */
    public fun run(request: LoadRequest): LoadResult =
        inTenant(request.tenantId, { plan(request) }) { plan ->
            checkKey(request.key)
            if (context.store.state(request.mapping.source)?.closed == true && !request.reopen) {
                throw LoadRefusedException("This load is closed; a run needs to say that it reopens it.")
            }
            LoadRun(context, request, plan).execute()
        }

    /**
     * Reads and transforms the old data and says what a run would reject, mark, merge and leave out (section 1). It writes
     * nothing, to no database and no file. Refused when the mapping does not fit the application.
     */
    public fun plan(request: LoadPlanRequest): LoadPlanReport =
        inTenant(request.tenantId, { model(build(request.mapping)) }) { LoadLook(context, request, it).look() }

    /**
     * Compares the old data with the new (section 12) and gives the report. There is no tolerance: the check passes only
     * when every difference of every check, every rejected row and every conflict of the last run is zero or has its line
     * among the accepted ones. It writes no record of the application and no row of the load map; it notes its verdict
     * in the state of the load, which `close` reads ([LoadCheckRequest.reportFolder] says when). Refused when the mapping
     * does not fit, a check in code names an entity that no module declares, no run has finished, or the accepted
     * differences cannot be read.
     */
    public fun check(request: LoadCheckRequest): LoadReport =
        inTenant(request.tenantId, {
            refuseUnknownCompares()
            build(request.mapping) to LoadAccepted.parse(request.accepted)
        }) { (plan, accepted) ->
            val report = LoadChecker(context, request, plan, accepted).check()
            LOG.log(System.Logger.Level.INFO) { "Check of the load: ${report.verdict}" }
            report
        }

    /**
     * Groups the old rows that the `merge` rules of the mapping take for one thing and writes them to the merge file
     * (section 10). What the file already says is kept: a new row joins its group unconfirmed. It writes nothing to the
     * database. Refused when the mapping does not fit or the file cannot be read.
     */
    public fun duplicates(request: LoadDuplicatesRequest): LoadDuplicatesResult =
        inTenant(request.tenantId, { build(request.mapping) }) { LoadDuplicates(request, it).find() }

    /**
     * Closes a load (section 9.5): raises each number series above the highest old number, and refuses further runs unless
     * they say that they reopen it. Refused unless the last check passed, with this mapping, and no run came after it, and
     * when it is not confirmed.
     */
    @Suppress("ThrowsCount")
    public fun close(request: LoadCloseRequest) {
        inTenant(request.tenantId, {}) {
            val source = request.mapping.source
            val state = context.store.state(source)
            val reason = whyNotClosed(state, request.mapping)
            if (reason != null) throw LoadRefusedException("The load of \"$source\" cannot be closed: $reason.")
            if (request.dryRun) return@inTenant
            if (!request.confirm()) throw LoadRefusedException("The close was not confirmed, and nothing was changed.")
            // The run raised them already; a series is never lowered, so this only makes up for one made or moved since.
            val series = LoadOutcome.parse(checkNotNull(state?.outcome)).series
            LoadSeriesNumbers.raise(context, series)
            context.unitOfWork.run { context.store.close(source) }
        }
    }

    // What every command does around its work: the tenant, the system as the actor, one command at a time, and no
    // exception that can repeat a value.
    @Suppress("ThrowsCount")
    private fun <P, T> inTenant(
        tenantId: UUID,
        prepare: () -> P,
        work: (P) -> T,
    ): T {
        check(TenantContext.currentCaller == null && !LoadScope.isActive) {
            "A load does not run for a caller: it is not part of a request (spec/load.md section 2)."
        }
        return QuietLogs.during {
            try {
                val prepared = prepare()
                checkTenant(tenantId)
                TenantContext.inTenant(tenantId) {
                    RecordScopes.runAsSystem {
                        SystemComponent.run(SystemComponent("load")) {
                            LoadLock.take(context.dataSource, context.vendor, tenantId).use { work(prepared) }
                        }
                    }
                }
            } catch (refused: LoadRefusedException) {
                throw refused
            } catch (failed: LoadFailedException) {
                throw failed
            } catch (interrupted: InterruptedException) {
                throw interrupted
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: Exception,
            ) {
                throw stopped(failure)
            }
        }
    }

    // A wrong name would leave the entity it means to the comparison by rows, and nobody would know.
    private fun refuseUnknownCompares() {
        val known = context.modules.manifests.flatMap { module -> module.entities.map { "${module.pascalName}.${it.name}" } }.toSet()
        val problems =
            context.checks.flatMap { check ->
                check.compares
                    .filterNot { it in known }
                    .map { "check \"${check.id}\": it says that it compares $it, which no installed module declares" }
            }
        if (problems.isNotEmpty()) throw LoadRefusedException(problems)
    }

    private fun build(mapping: LoadMapping): LoadPlan =
        LoadPlan.build(
            mapping,
            context.writers,
            context.transforms,
            context.modules,
            context.series,
            context.records::scale,
            context.records::has,
        )

    @Suppress("ThrowsCount")
    private fun plan(request: LoadRequest): LoadPlan {
        if (request.mapping.users != null && (request.usersFile == null || context.users == null)) {
            throw LoadRefusedException("The mapping has \"users\": the run needs a users file, and the load program a LoadUserDirectory.")
        }
        val plan = model(build(request.mapping))
        if (plan.history.isNotEmpty() && context.audit == null) {
            throw LoadRefusedException("The mapping has \"history\": the load program needs the audit module.")
        }
        val unknown = request.overwrite.filter { wanted -> plan.entries.none { it.entity == wanted } }
        if (unknown.isNotEmpty()) {
            throw LoadRefusedException("The mapping has no entry of ${unknown.joinToString()}, which the run is to overwrite.")
        }
        context.records.listen()
        return plan
    }

    // What the data model of the application must have for the plan.
    private fun model(plan: LoadPlan): LoadPlan {
        val notHeld =
            plan.series
                .flatMap { it.fields }
                .filter { !context.records.has(it.entry.writer.recordType, it.field.name) }
                .map { "series: ${it.entry.writer.recordType.simpleName} has no property ${it.field.name}" }
        if (notHeld.isNotEmpty()) throw LoadRefusedException(notHeld.distinct())
        val missing =
            plan.entries
                .filter { !context.records.hasUuidKey(it.writer.recordType) }
                .map {
                    "${it.entity} from ${it.mapping.name}: the data model has no entity ${it.writer.recordType.simpleName} with a Guid key"
                }
        if (missing.isNotEmpty()) throw LoadRefusedException(missing)
        return plan
    }

    @Suppress("ThrowsCount")
    private fun checkTenant(tenantId: UUID) {
        if (tenantId == UUID(0, 0)) throw LoadRefusedException("A load is given the id of its tenant.")
        if (context.tenancy.mode == TenancyMode.SINGLE) {
            if (context.tenancy.builtInTenantId != tenantId) {
                throw LoadRefusedException("A single deployment has one tenant, and the run names another.")
            }
        } else if (context.tenants != null && context.tenants.findById(tenantId) == null) {
            throw LoadRefusedException("There is no tenant $tenantId.")
        }
    }

    private fun checkKey(key: LoadKey) {
        val stored = context.store.fingerprint()
        if (stored != null && stored != key.fingerprint) {
            throw LoadRefusedException("This database holds records that were loaded with another load key.")
        }
    }
}

private fun whyNotClosed(
    state: StateRow?,
    mapping: LoadMapping,
): String? =
    when {
        state == null -> "nothing was loaded"
        state.closed -> "it is closed already"
        !state.finished -> "the last run did not finish"
        state.checkedRun != state.run -> "there is no check after the last run"
        !state.passed -> "the last check did not pass"
        state.checkedMapping != mapping.fingerprint -> "the mapping is not the one of the last check"
        else -> null
    }

// Neither the message nor the exception goes on: either can repeat a value. Its type and the database's code say what
// happened.
private fun stopped(failure: Exception): LoadFailedException =
    LoadFailedException("The run stopped: " + LoadStopped.describe(failure)).also { it.trace = LoadStopped.trace(failure) }

/** What a run works with, taken from the application. */
internal class LoadContext(
    val unitOfWork: UnitOfWork,
    val records: LoadRecords,
    val store: LoadStore,
    val dataSource: DataSource,
    val vendor: SqlVendor,
    val modules: ModuleSet,
    val writers: List<LoadWriter<*>>,
    val transforms: List<LoadTransform>,
    val audit: AuditTrail?,
    val tenancy: TenancyOptions,
    val tenants: TenantDirectory?,
    val series: List<LoadSeries>,
    val sequences: SequenceAdmin?,
    val users: LoadUserDirectory?,
    val checks: List<LoadCheck>,
    val files: LoadFileAdder? = null,
)

// An exception and what caused it.
internal fun causes(failure: Throwable): Sequence<Throwable> = generateSequence(failure) { it.cause }

internal val LOG = System.getLogger(QuietLogs.LOGGER)

/** A record that somebody changed between the moment the run looked and the moment it wrote. */
internal class LoadChangedSince : RuntimeException()

/** One row to write: a new record, or the update of the one the map names, whose version the run saw. */
internal class Work(
    val row: PreparedRow,
    val known: MapRow?,
    val version: String?,
    val overwrite: Boolean,
)

/** One run: what it has counted and listed so far. */
@Suppress("TooManyFunctions", "LargeClass")
internal class LoadRun(
    val context: LoadContext,
    val request: LoadRequest,
    val plan: LoadPlan,
) {
    val rejected = mutableListOf<LoadRejection>()
    val listed = mutableListOf<LoadListed>()
    val marked = mutableListOf<LoadMarked>()
    private val changes = LinkedHashMap<Triple<String, String, String>, Pair<Int, BigDecimal>>()
    private val unmatched = HashSet<String>()
    private var users: Map<String, UUID?> = emptyMap()
    private val entities = plan.entries.map { it.entity }.toSet()

    // The keys of the rows each entry read and keeps: what is in the map and not here is gone.
    val seen = HashMap<PlanEntry, HashSet<UUID>>()

    // The keys of the rows each entry read and leaves out: a record that is gone and has one of them still has its old row.
    val leftOutKeys = HashMap<PlanEntry, HashSet<UUID>>()
    private var confirmed = LoadConfirmation(0, 0)
    private var overwritten = 0
    val merges = LoadMerges(this)

    fun execute(): LoadResult =
        request.source.open().use { snapshot ->
            PlanFiles.require(context.files, plan.files, request.mappingFolder)
            val canWrite = snapshot.canWrite(plan.tables())
            val results = mutableListOf<LoadEntryResult>()
            request.mapping.users?.let {
                users =
                    LoadUsers.resolve(
                        snapshot,
                        it,
                        request.mapping.secretColumns,
                        checkNotNull(request.usersFile),
                        checkNotNull(context.users),
                    )
            }
            merges.plan()
            // Read before anything is written: a number that would exist twice refuses the whole run.
            val numbers = LoadSeriesNumbers(context, request.mapping.source, request.tenantId, request.key, plan, users, merges.into)
            val highest = numbers.check(snapshot, listed)
            confirmed = LoadSecondRun(this).confirm(snapshot)
            // Before the first record: from here on nobody types a number that a row still to come holds, also when the
            // run stops half way. A series raised too early only leaves a gap.
            LoadSeriesNumbers.raise(context, highest)
            // From here on the database is written: an earlier check no longer says anything about it.
            context.unitOfWork.run { context.store.begin(request.mapping.source) }
            plan.entries.forEachIndexed { i, entry ->
                val result = LoadEntryResult(entry.entity, entry.mapping.name)
                results += result
                load(snapshot, entry, result)
                val rest = plan.entries.drop(i + 1)
                if (rest.none { it.entity == entry.entity }) {
                    // Before the entries of other entities: their references point to the survivors.
                    merges.merge(entry.entity)
                    count(entry)
                }
                if (rest.none { it.writer.module == entry.writer.module }) rebuild(entry.writer.module)
            }
            val second = LoadSecondRun(this)
            plan.entries.filter { it.mapping.later.isNotEmpty() }.forEach { second.later(snapshot, it) }
            val deletedGone = second.gone(confirmed.deleted, results)
            // After the records, the merges and what is gone: the history of a row is of the record that holds it now.
            val history = LoadCarry(this).carry(snapshot)
            val files = LoadAttach(this).attach(snapshot)
            // What the last passes wrote is in the read models too.
            plan.entries
                .filter { it.mapping.later.isNotEmpty() || deletedGone > 0 }
                .map { it.writer.module }
                .distinct()
                .forEach(::rebuild)
            val done =
                LoadResult(
                    snapshot.readAt,
                    canWrite,
                    results,
                    rejected,
                    listed,
                    marked,
                    changes.map { (key, sum) -> LoadChangedValue(key.first, key.second, key.third, sum.first, sum.second) },
                    deletedGone,
                    merges.unfinished,
                    history,
                    files,
                )
            finish(done, highest)
            done
        }

    // What the run leaves for the check and the close.
    private fun finish(
        result: LoadResult,
        series: Map<String, Long>,
    ) {
        val lines =
            result.rejected.map { LineRow("rejected", it.entity, it.legacyId.orEmpty(), it.field.orEmpty(), it.code) } +
                result.listed.map { LineRow(if (it.conflict) "conflict" else "listed", it.entity, it.legacyId, "", it.code) }
        val counts =
            result.entries.map {
                LoadReportCounts(
                    it.entity,
                    it.table,
                    it.read,
                    it.created,
                    it.updated,
                    it.unchanged,
                    it.kept,
                    it.merged,
                    it.rejected,
                    it.leftOut,
                    it.deleted,
                    it.erased,
                    it.goneAbsent,
                    it.goneLeftOut,
                )
            }
        val outcome =
            LoadOutcome(request.mapping.fingerprint, result.readAt, result.sourceUserCanWrite, counts, result.changedValues, series)
        context.unitOfWork.run { context.store.finish(request.mapping.source, outcome.toJson(), lines) }
    }

    /**
     * The rows of the entry that it keeps, prepared, each with how many rows have its key; rows with one key follow each
     * other. With [counted] the rows read and left out are counted there;
     * [leftOut] gets the map keys of the rows left out.
     */
    fun readRows(
        snapshot: LoadSnapshot,
        entry: PlanEntry,
        counted: LoadEntryResult?,
        leftOut: MutableSet<UUID>? = null,
        block: (PreparedRow, Int) -> Unit,
    ) {
        rowsOf(snapshot, plan, request.mapping.source, entry, users, counted, leftOut) { row, rows ->
            stopIfInterrupted()
            block(row, rows)
        }
    }

    private fun load(
        snapshot: LoadSnapshot,
        entry: PlanEntry,
        result: LoadEntryResult,
    ) {
        val batch = mutableListOf<PreparedRow>()
        val keys = seen.getOrPut(entry) { HashSet() }
        val leftOut = leftOutKeys.getOrPut(entry) { HashSet() }
        readRows(snapshot, entry, result, leftOut) { row, rows ->
            notice(entry, row)
            row.legacyKey?.let { keys.add(LegacyIds.shortOfKey(it)) }
            // Written after the rows of the entity, when its survivor has its record.
            if (merges.takes(entry, result, row, rows)) return@readRows
            // Rows with one key: a key that is not unique, or a joined table with more than one row for it. All of them
            // are one rejection.
            if (rows > 1) {
                result.rejected += rows - 1
                row.rejection = LoadRowException(Codes.DUPLICATE)
            }
            val rejection = row.rejection
            if (rejection != null) {
                reject(entry, result, row, rejection)
            } else {
                batch += row
                if (batch.size == request.batchSize) {
                    write(entry, result, batch)
                    batch.clear()
                }
            }
        }
        if (batch.isNotEmpty()) write(entry, result, batch)
    }

    fun stopIfInterrupted() {
        if (Thread.interrupted()) throw InterruptedException("The load was interrupted.")
    }

    fun idOf(
        entry: PlanEntry,
        legacyId: String,
    ): UUID = request.key.idOf(request.tenantId, entry.entity, legacyId)

    fun reject(
        entry: PlanEntry,
        result: LoadEntryResult,
        row: PreparedRow,
        rejection: LoadRowException,
    ) {
        result.rejected++
        rejected += LoadRejection(entry.entity, row.legacyId, rejection.field, rejection.code)
        LOG.log(System.Logger.Level.WARNING) {
            "Load of ${entry.entity}: a row is rejected, ${rejection.code} ${rejection.field.orEmpty()}, record " +
                row.legacyId?.let { idOf(entry, it) }
        }
    }

    private fun write(
        entry: PlanEntry,
        result: LoadEntryResult,
        rows: List<PreparedRow>,
    ) {
        val ready = resolve(entry, result, classify(entry, result, rows))
        if (ready.isNotEmpty()) {
            val failed = writeRows(entry, ready)
            for (work in ready) {
                val row = work.row
                when {
                    row !in failed -> {
                        if (work.known == null) result.created++ else result.updated++
                        report(entry, row)
                    }

                    row.leftOut != null -> {
                        result.leftOut++
                        listed += LoadListed(entry.entity, checkNotNull(row.legacyId), checkNotNull(row.leftOut))
                    }

                    // No reason: a person changed the record while the run was at work.
                    failed[row] == null -> {
                        keep(entry, result, row, "kept", conflict = true)
                    }

                    else -> {
                        reject(entry, result, row, checkNotNull(failed[row]))
                    }
                }
            }
        }
        LOG.log(System.Logger.Level.INFO) {
            "Load of ${entry.entity}: ${result.read} rows read, ${result.created} created and ${result.updated} updated " +
                "so far, ${result.rejected} rejected, ${result.unchanged} unchanged"
        }
    }

    // What is said of every old row that is read, written or not.
    private fun notice(
        entry: PlanEntry,
        row: PreparedRow,
    ) {
        if (row.inexactTime) listed += LoadListed(entry.entity, checkNotNull(row.legacyId), "inexact-time")
        for (user in row.unmatchedUsers.filter(unmatched::add)) {
            val from = checkNotNull(request.mapping.users).from
            listed += LoadListed(from, LegacyIds.of(request.mapping.source, from, listOf(user)).value, "unmatched-user")
        }
    }

    // What is said of a row that was written.
    private fun report(
        entry: PlanEntry,
        row: PreparedRow,
    ) {
        val legacyId = checkNotNull(row.legacyId)
        val id = idOf(entry, legacyId)
        marked += row.written.map { (code, field) -> LoadMarked(entry.entity, legacyId, id, field, code) }
        for ((field, rule, difference) in row.changes) {
            changes.merge(Triple(entry.entity, field, rule), 1 to difference) { a, b -> (a.first + b.first) to (a.second + b.second) }
        }
    }

    // What a row that is in the load map already gets: nothing, a place in the list, or an update (section 9.2).
    private fun classify(
        entry: PlanEntry,
        result: LoadEntryResult,
        rows: List<PreparedRow>,
    ): List<Work> {
        val loaded = context.store.map(entry.entity, rows.map { checkNotNull(it.legacyKey) })
        val erased = context.store.tombstones(entry.entity, rows.mapNotNull { it.legacyKey }.filter { it !in loaded })
        val records = records(entry, loaded.values.map { it.newId })
        return rows.mapNotNull { row ->
            val known = loaded[row.legacyKey]
            if (known != null) {
                compare(entry, result, row, known, records[known.newId])
            } else if (row.legacyKey in erased) {
                result.erased++
                listed += LoadListed(entry.entity, checkNotNull(row.legacyId), "erased")
                null
            } else {
                Work(row, null, null, false)
            }
        }
    }

    private fun compare(
        entry: PlanEntry,
        result: LoadEntryResult,
        row: PreparedRow,
        known: MapRow,
        record: RecordState?,
    ): Work? {
        if (record == null || record.deleted) {
            result.deleted++
            listed += LoadListed(entry.entity, checkNotNull(row.legacyId), "deleted")
            return null
        }
        // Without versions nobody can tell whether a person changed the record, so it is never written again.
        val versioned = record.version != null && known.version != null
        val changedRow = known.hash != row.hash
        val changedRecord = versioned && record.version != known.version
        val canUpdate = entry.writer.update != null
        return when {
            changedRecord && canUpdate && entry.entity in request.overwrite && overwritten < confirmed.overwritten -> {
                overwritten++
                Work(row, known, record.version, true)
            }

            changedRecord -> {
                keep(entry, result, row, "kept", conflict = changedRow)
                null
            }

            !changedRow -> {
                result.unchanged++
                null
            }

            canUpdate && versioned -> {
                Work(row, known, record.version, false)
            }

            else -> {
                keep(entry, result, row, "not-updatable")
                null
            }
        }
    }

    fun records(
        entry: PlanEntry,
        ids: Collection<UUID>,
    ): Map<UUID, RecordState> = context.unitOfWork.run { context.records.read(entry.writer.recordType, ids) }

    private fun keep(
        entry: PlanEntry,
        result: LoadEntryResult,
        row: PreparedRow,
        code: String,
        conflict: Boolean = false,
    ) {
        result.kept++
        listed += LoadListed(entry.entity, checkNotNull(row.legacyId), code, conflict)
    }

    /** The new ids of the references, from the map of this tenant, for the records that are there and not deleted. */
    fun targets(rows: List<PreparedRow>): Map<Pair<String, String>, UUID> {
        val targets =
            rows
                .flatMap { it.references }
                .groupBy({ checkNotNull(it.first.target) }, { it.second })
        val ids = HashMap<Pair<String, String>, UUID>()
        for ((target, legacyIds) in targets) {
            // A reference to a merged row points to the record of its survivor.
            val asked =
                legacyIds.distinct().associate {
                    LegacyIds.sha256(it) to LegacyIds.sha256(merges.into[target.entity to it] ?: it)
                }
            val found = context.store.map(target.entity, asked.values)
            val records = records(target, found.values.map { it.newId })
            for ((key, lookup) in asked) {
                val row = found[lookup] ?: continue
                // A reference to a record that is deleted has nothing to point to (section 5.1).
                if (records[row.newId]?.deleted == false) ids[target.entity to key] = row.newId
            }
        }
        return ids
    }

    // Of the references without a record, those whose old row has a tombstone (section 9.3).
    private fun erased(
        rows: List<PreparedRow>,
        found: Map<Pair<String, String>, UUID>,
    ): Map<Pair<String, String>, UUID?> =
        rows
            .flatMap { it.references }
            .filter { target(found, it) == null }
            .groupBy({ checkNotNull(it.first.target).entity }, { it.second })
            .flatMap { (entity, legacyIds) ->
                // A merged row is erased with its survivor, also one that has no tombstone of its own.
                val asked =
                    legacyIds.distinct().associate {
                        LegacyIds.sha256(it) to LegacyIds.sha256(merges.into[entity to it] ?: it)
                    }
                val there = context.store.erasedRecords(entity, asked.keys + asked.values)
                // What the erasure left of the row's own record, or else of its survivor's.
                asked
                    .filter { (own, survivor) -> own in there || survivor in there }
                    .map { (own, survivor) -> (entity to own) to (there[own] ?: there[survivor]) }
            }.toMap()

    // A row whose reference has no record is rejected. A new record leaves the fields of "later" empty; an update fills
    // what has a target already.
    @Suppress("CyclomaticComplexMethod")
    private fun resolve(
        entry: PlanEntry,
        result: LoadEntryResult,
        work: List<Work>,
    ): List<Work> {
        val later = entry.mapping.later
        val ids = targets(work.map { it.row })
        val erased = erased(work.map { it.row }, ids)
        return work.filter { one ->
            val row = one.row
            for (name in later) {
                val references = row.references.filter { it.first.name == name }
                if (references.isNotEmpty() || row.values[name] != null) {
                    row.pending = row.pending || one.known == null || references.any { target(ids, it) == null }
                }
                if (one.known == null) row.values[name] = null
            }
            var missing: Pair<PlanField, String>? = null
            for (reference in row.references) {
                val name = reference.first.name
                val waits = name in later
                if (waits && one.known == null) continue
                // An issued document names what the erasure of its party left behind, where its writer says so.
                val left = if (name in entry.writer.resolvesErased) erased[keyOf(reference)] else null
                val id = target(ids, reference) ?: left?.also { row.erased += name }
                when {
                    id != null -> row.values[name] = id
                    waits -> row.values[name] = null
                    else -> missing = reference
                }
            }
            missing?.let { (field, legacyId) ->
                val code = if (keyOf(field to legacyId) in erased) Codes.REFERENCE_ERASED else Codes.UNKNOWN_VALUE
                reject(entry, result, row, LoadRowException(code, field.name))
            }
            missing == null
        }
    }

    fun target(
        ids: Map<Pair<String, String>, UUID>,
        reference: Pair<PlanField, String>,
    ): UUID? = ids[keyOf(reference)]

    private fun keyOf(reference: Pair<PlanField, String>): Pair<String, String> =
        checkNotNull(reference.first.target).entity to LegacyIds.sha256(reference.second)

    // One batch: one transaction with the records and their map rows. It is first written without a savepoint per row,
    // which takes far fewer round trips; when anything in it fails, all of it is rolled back and written again row by row,
    // so a bad row is rejected alone. Answers the rows that were not written: why, or null for a record that a person
    // changed meanwhile.
    private fun writeRows(
        entry: PlanEntry,
        rows: List<Work>,
    ): Map<PreparedRow, LoadRowException?> {
        val fast = context.unitOfWork as? BatchesWithoutSavepoints
        if (fast != null) {
            // Set when the commit of an attempt is sent: only a failure from there on may have left the rows written.
            var committing = false
            try {
                return fast.runBatchWithoutSavepoints({ committing = true }) { batch ->
                    committing = false
                    writeBatch(batch, entry, rows, alone = false)
                }
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                // Whatever failed, the second pass finds the row or fails with what stops the run. A commit that failed
                // without the database saying no may have arrived: its rows would be refused for their own keys, so
                // nothing is written again; the next run finds what arrived in the map.
                if (failure is LoadRefusedException || (committing && !commitRefused(failure))) throw failure
                LOG.log(System.Logger.Level.INFO) { "Load of ${entry.entity}: a batch is written again row by row" }
            }
        }
        return context.unitOfWork.runBatch({ true }) { writeBatch(it, entry, rows, alone = true) }
    }

    // Inside the work of a batch: one that the database makes repeat starts again from nothing.
    private fun writeBatch(
        batch: UnitOfWorkBatch,
        entry: PlanEntry,
        rows: List<Work>,
        alone: Boolean,
    ): Map<PreparedRow, LoadRowException?> =
        LoadScope.run { scope ->
            val failed = HashMap<PreparedRow, LoadRowException?>()
            val written = Written()
            batch.item {
                if (context.store.fingerprint() == null) context.store.storeFingerprint(request.key.fingerprint)
            }
            for (work in rows) {
                stopIfInterrupted()
                try {
                    val made =
                        batch.item {
                            if (work.known != null) {
                                update(scope, entry, work)
                                null
                            } else {
                                // Alone, the map row and the marks belong to the savepoint of their record.
                                create(scope, entry, work.row).also { if (alone) save(Written().apply { add(it) }) }
                            }
                        }
                    if (!alone) made?.let(written::add)
                    // Only of an item that is kept.
                    written.changed(scope.changed, work.known, made)
                } catch (
                    @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
                ) {
                    if (!alone) throw failure
                    failed[work.row] = whyNotWritten(work, failure)
                }
            }
            batch.item { save(written) }
            failed
        }

    // Why a row that was written alone is not: the reason of a rejection, or null when it is no rejection (the writer
    // left the row out, or a person changed the record). What stops the run is thrown.
    private fun whyNotWritten(
        work: Work,
        failure: RuntimeException,
    ): LoadRowException? {
        if (failure is LeftOutException) {
            work.row.leftOut = failure.code
            return null
        }
        return if (work.known != null && isConflict(failure)) null else rejection(failure) ?: throw failure
    }

    private fun save(written: Written) {
        context.store.insertAll(written.map)
        context.store.insertAllMarks(written.marks)
        context.store.follow(written.changes)
    }

    // What the rows of a batch leave for the load's own tables.
    private class Written {
        val map = mutableListOf<MapRow>()
        val marks = mutableListOf<MarkRow>()
        val changes = LinkedHashMap<UUID, RecordChange>()

        fun add(created: Created) {
            map += created.map
            marks += created.marks
        }

        // The map row of the item's own record was written with its version of now: nothing is left to follow for it,
        // and what a later row does to it starts from that version.
        fun changed(
            versions: Map<UUID, RecordChange>,
            known: MapRow?,
            made: Created?,
        ) {
            val own = known?.newId ?: made?.map?.newId
            versions.forEach { (id, change) ->
                if (id == own) {
                    changes.remove(id)
                } else {
                    changes[id] = RecordChange(changes[id]?.from ?: change.from, change.to)
                }
            }
        }
    }

    private class Created(
        val map: MapRow,
        val marks: List<MarkRow>,
    )

    private fun record(
        entry: PlanEntry,
        id: UUID,
        legacyId: String,
        erased: Set<String>,
    ): LoadRecord =
        LoadRecord(id, legacyId).also {
            it.mayMark = entry.writer.mayMark.toSet()
            it.erased = erased
            it.entities = entities
        }

    private fun create(
        scope: LoadScope,
        entry: PlanEntry,
        row: PreparedRow,
    ): Created {
        val legacyId = checkNotNull(row.legacyId)
        val id = idOf(entry, legacyId)
        val body = bind(entry, row)
        return scope.item(id, further = { request.key.idOf(request.tenantId, entry.entity, legacyId, it) }) {
            // Only a create may leave a row out: the record of an update names no such code.
            val target = record(entry, id, legacyId, row.erased).also { it.mayLeaveOut = entry.writer.mayLeaveOut.toSet() }
            val created = entry.writer.createFrom(body, target)
            // What the save said of the record; a create that writes it past Hibernate is read back.
            // What the save of a line says has no version: its fingerprint is of the row as it is read back.
            val saved =
                scope.saved?.takeIf {
                    entry.writer.recordType.java
                        .isAssignableFrom(it.type) && !isLine(entry.writer.recordType)
                }
            val state =
                saved?.let { RecordState(it.version, deleted = false, unowned = it.unowned) }
                    ?: records(entry, listOf(created))[created]
            if (created != id || state == null) {
                throw LoadRefusedException(
                    "The create of ${entry.entity} does not take the id of its record from the load: it must take it from " +
                        "IdGenerator before any other, or set the id it is given.",
                )
            }
            // The marks of the values, of the module's rules and of a missing owner.
            val owner = if (state.unowned) listOf("no-owner" to "") else emptyList()
            row.written = (row.marks + target.marks + owner).distinct()
            Created(
                MapRow(
                    entry.entity,
                    checkNotNull(row.legacyKey),
                    legacyId,
                    row.fullKey,
                    id,
                    row.hash,
                    state.version,
                    if (row.pending) "pending" else "created",
                ),
                row.written.map { (code, field) -> MarkRow(entry.entity, id, code, field) },
            )
        }
    }

    // The update of a record by its old row. The map row and the marks are replaced in the same savepoint.
    private fun update(
        scope: LoadScope,
        entry: PlanEntry,
        work: Work,
    ) {
        val row = work.row
        val id = checkNotNull(work.known).newId
        writeRecord(scope, entry, row, id, work.version, work.overwrite) { record, version ->
            // An owner is only seen when the record itself was written; else what was said about it stays.
            val rootWritten = id in scope.changed
            val owner = if (rootWritten && records(entry, listOf(id))[id]?.unowned == true) listOf("no-owner" to "") else emptyList()
            row.written = (row.marks + record.marks + owner).distinct()
            context.store.deleteMarks(entry.entity, id, keep = if (rootWritten) null else "no-owner")
            context.store.insertMarks(entry.entity, id, row.written)
            val state = if (row.pending) "pending" else "created"
            context.store.updated(entry.entity, checkNotNull(row.legacyKey), row.hash, version, state)
        }
    }

    /**
     * Calls the module's update for a record the load made, inside an item of a batch. It never overwrites a change the
     * run does not know of. Answers what the writer said of the record and its version now; the versions the item changed
     * are in the scope until the next item.
     */
    fun <T> writeRecord(
        scope: LoadScope,
        entry: PlanEntry,
        row: PreparedRow,
        id: UUID,
        expected: String?,
        audited: Boolean,
        then: (LoadRecord, String?) -> T,
    ): T {
        val legacyId = checkNotNull(row.legacyId)
        val body = bind(entry, row)
        // Further ids of an update are not those of the create, nor those of another update.
        val further = { n: Int -> request.key.idOf(request.tenantId, entry.entity, "$legacyId\n${row.hash}", n) }
        return scope.item(id, exists = true, further = further) {
            scope.audited = audited
            // A line has no version that its save would check: what is stored is compared before and read after.
            val line = isLine(entry.writer.recordType)
            if (line && records(entry, listOf(id))[id]?.version != expected) throw LoadChangedSince()
            val target = record(entry, id, legacyId, row.erased)
            entry.writer.updateFrom(body, target)
            // What the writer left unsaved is saved here, so that its version is known.
            context.unitOfWork.run { }
            val change = scope.changed[id]
            if (change != null && change.from != expected) throw LoadChangedSince()
            val now = if (line) records(entry, listOf(id))[id]?.version else change?.to
            then(target, now ?: expected)
        }
    }

    // The version in the map follows a write that the load made to a record it had loaded before.
    fun follow(scope: LoadScope) {
        scope.changed.forEach { (changed, versions) -> context.store.follow(changed, versions.from, versions.to) }
    }

    // One entry of the audit log for what loads wrote and no entry has counted, in the transaction that marks it
    // counted (section 7.1).
    private fun count(entry: PlanEntry) {
        context.unitOfWork.run { outbox ->
            val count = context.store.count(entry.entity)
            if (count > 0) context.audit?.recordLoad(outbox, entry.writer.module, entry.writer.entity, count)
        }
    }

    private fun rebuild(module: String) {
        plan.entries
            .map { it.writer }
            .filter { it.module == module }
            .distinct()
            .mapNotNull { it.rebuild }
            .forEach { rebuild ->
                val changed =
                    LoadScope.run { scope ->
                        rebuild()
                        scope.changed
                    }
                context.unitOfWork.run { changed.forEach { (id, versions) -> context.store.follow(id, versions.from, versions.to) } }
            }
    }
}

/**
 * The rows of an entry that it keeps, prepared, each with how many rows have its key; rows with one key follow each
 * other. With [counted] the rows read and left out are counted there; [leftOut] gets the short map keys of the rows left
 * out.
 */
internal fun rowsOf(
    snapshot: LoadSnapshot,
    plan: LoadPlan,
    source: String,
    entry: PlanEntry,
    users: Map<String, UUID?>,
    counted: LoadEntryResult?,
    leftOut: MutableSet<UUID>? = null,
    block: (PreparedRow, Int) -> Unit,
) {
    var previous: PreparedRow? = null
    var rows = 0
    snapshot.read(entry.read) { values ->
        counted?.let { it.read++ }
        if (!LoadValues.keeps(entry, values)) {
            counted?.let { it.leftOut++ }
            leftOut?.let { keys -> shortKey(source, entry, values)?.let(keys::add) }
            return@read
        }
        val prepared = LoadValues.prepare(plan, source, entry, values, users)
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

// The short key of a row in the load map; null when the row has no usable key, so that no record was made from it.
private fun shortKey(
    source: String,
    entry: PlanEntry,
    values: List<Any?>,
): UUID? =
    try {
        LoadValues.key(values.take(entry.read.keyLength))?.let {
            LegacyIds.short(LegacyIds.of(source, entry.mapping.name, it).value)
        }
    } catch (
        @Suppress("SwallowedException") unusable: LoadRowException,
    ) {
        null
    } catch (
        // A type that cannot be a key: a row that is left out stops nothing.
        @Suppress("SwallowedException") unusable: LoadRefusedException,
    ) {
        null
    }

internal fun bind(
    entry: PlanEntry,
    row: PreparedRow,
): Any {
    val constructor = checkNotNull(entry.writer.request.primaryConstructor)
    val arguments =
        constructor.parameters
            .filter { it.name in row.values }
            .associateWith { parameter ->
                row.values[parameter.name].also {
                    // Nothing is filled in silently: no value for a field that cannot be empty fails the row.
                    if (it == null && !parameter.type.isMarkedNullable) throw LoadRowException(Codes.REQUIRED, parameter.name)
                }
            }
    return try {
        constructor.callBy(arguments)
    } catch (refused: InvocationTargetException) {
        // What the request itself checks.
        throw refused.targetException
    }
}

private const val SERVER_ERRORS = 500

// MySQL: a value that is no value of its column, a check constraint.
private val MYSQL_VALUE_ERRORS = setOf(1366, 3819)

// Why a row is rejected, or null for what stops the run: a database that is gone, a fault of the program.
internal fun rejection(failure: RuntimeException): LoadRowException? {
    // A lost race stops the run: the same request goes on.
    if (SqlVendor.isSerializationFailure(failure) || isConflict(failure)) return null
    causes(failure).filterIsInstance<LoadRowException>().firstOrNull()?.let { return it }
    return when {
        failure is ValidationException -> {
            val item = failure.items.first()
            LoadRowException(item.code.value, (item.location as? ProblemLocation.Pointer)?.pointer?.removePrefix("/"))
        }

        failure is UniqueViolationException -> {
            LoadRowException(Codes.DUPLICATE)
        }

        failure is EolentException && failure.type.status < SERVER_ERRORS -> {
            LoadRowException(failure.type.code.value)
        }

        failure is IllegalArgumentException || causes(failure).any(::refusedByTheDatabase) -> {
            LoadRowException(Codes.INVALID)
        }

        else -> {
            null
        }
    }
}

// A lost serialization, an integrity rule or a trigger that raises: the database says that it did not commit.
private fun commitRefused(failure: RuntimeException): Boolean =
    SqlVendor.isSerializationFailure(failure) ||
        causes(failure).filterIsInstance<SQLException>().any {
            val state = it.sqlState.orEmpty()
            state.startsWith("23") || state.startsWith("P0")
        }

/** Whether somebody else changed the record between the look of the run and its write. */
internal fun isConflict(failure: RuntimeException): Boolean =
    causes(failure).any {
        it is LoadChangedSince || it is ConcurrencyConflictException || it is OptimisticLockException ||
            it is StaleStateException
    }

// A value the database does not take (class 22), an integrity rule (class 23) or a trigger or check that raises.
private fun refusedByTheDatabase(cause: Throwable): Boolean {
    if (cause is org.hibernate.PropertyValueException) return true
    val failure = cause as? SQLException ?: return false
    val state = failure.sqlState.orEmpty()
    return state.startsWith("22") || state.startsWith("23") || state == "P0001" || state == "45000" ||
        failure.errorCode in MYSQL_VALUE_ERRORS
}
