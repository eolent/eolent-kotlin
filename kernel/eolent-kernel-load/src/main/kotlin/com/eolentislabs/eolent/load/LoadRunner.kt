package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.EolentException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.events.SystemComponent
import com.eolentislabs.eolent.kernel.loading.LoadRowException
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenancyMode
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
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
) {
    init {
        require(batchSize >= 1) { "A batch has at least one row." }
    }
}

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
    @Suppress("ThrowsCount")
    public fun run(request: LoadRequest): LoadResult {
        check(TenantContext.currentCaller == null && !LoadScope.isActive) {
            "A load does not run for a caller: it is not part of a request (spec/load.md section 2)."
        }
        return QuietLogs.during {
            try {
                inTenant(request)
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

    // Neither the message nor the exception goes on: either can repeat a value. Its type and where it was thrown say
    // what happened.
    private fun stopped(failure: Exception): LoadFailedException {
        val state = causes(failure).filterIsInstance<SQLException>().firstNotNullOfOrNull { it.sqlState }
        val trace = failure.stackTrace.joinToString("\n") { "\tat $it" }
        return LoadFailedException("The run stopped: ${failure.javaClass.simpleName}${state?.let { " $it" }.orEmpty()}.\n$trace")
    }

    private fun inTenant(request: LoadRequest): LoadResult {
        val plan = plan(request)
        checkTenant(request.tenantId)
        return TenantContext.inTenant(request.tenantId) {
            RecordScopes.runAsSystem {
                SystemComponent.run(SystemComponent("load")) {
                    LoadLock.take(context.dataSource, context.vendor, request.tenantId).use {
                        checkKey(request.key)
                        LoadRun(context, request, plan).execute()
                    }
                }
            }
        }
    }

    @Suppress("ThrowsCount")
    private fun plan(request: LoadRequest): LoadPlan {
        if (request.mapping.users != null && (request.usersFile == null || context.users == null)) {
            throw LoadRefusedException("The mapping has \"users\": the run needs a users file, and the load program a LoadUserDirectory.")
        }
        val plan =
            LoadPlan.build(request.mapping, context.writers, context.transforms, context.modules, context.series, context.records::scale)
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
        context.records.listen()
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
)

// A record that somebody else's code gave another id, or a number: the run cannot go on with such a create.
private fun causes(failure: Throwable): Sequence<Throwable> = generateSequence(failure) { it.cause }

private val LOG = System.getLogger(QuietLogs.LOGGER)

/** One run: what it has counted and listed so far. */
@Suppress("TooManyFunctions")
internal class LoadRun(
    private val context: LoadContext,
    private val request: LoadRequest,
    private val plan: LoadPlan,
) {
    private val rejected = mutableListOf<LoadRejection>()
    private val listed = mutableListOf<LoadListed>()
    private val marked = mutableListOf<LoadMarked>()
    private val changes = LinkedHashMap<Triple<String, String, String>, Pair<Int, BigDecimal>>()
    private val unmatched = HashSet<String>()
    private var users: Map<String, UUID?> = emptyMap()
    private val entities = plan.entries.map { it.entity }.toSet()

    fun execute(): LoadResult =
        request.source.open().use { snapshot ->
            val tables = plan.entries.flatMap { entry -> listOf(entry.mapping.from) + entry.mapping.joins.map { it.table } }.distinct()
            val canWrite = snapshot.canWrite(tables)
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
            // Read before anything is written: a number that would exist twice refuses the whole run.
            val numbers = LoadSeriesNumbers(context, request, plan, users)
            val highest = numbers.check(snapshot, listed)
            // Before the first record: from here on nobody types a number that a row still to come holds, also when the
            // run stops half way. A series raised too early only leaves a gap.
            numbers.raise(highest)
            plan.entries.forEachIndexed { i, entry ->
                val result = LoadEntryResult(entry.entity, entry.mapping.name)
                results += result
                load(snapshot, entry, result)
                val rest = plan.entries.drop(i + 1)
                if (rest.none { it.entity == entry.entity }) count(entry)
                if (rest.none { it.writer.module == entry.writer.module }) rebuild(entry.writer.module)
            }
            LoadResult(
                snapshot.readAt,
                canWrite,
                results,
                rejected,
                listed,
                marked,
                changes.map { (key, sum) -> LoadChangedValue(key.first, key.second, key.third, sum.first, sum.second) },
            )
        }

    // The rows of the entry that it keeps, prepared; rows with one key follow each other.
    private fun load(
        snapshot: LoadSnapshot,
        entry: PlanEntry,
        result: LoadEntryResult,
    ) {
        val batch = mutableListOf<PreparedRow>()
        var previous: PreparedRow? = null
        var rows = 0

        fun take() {
            val row = previous ?: return
            notice(entry, row)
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

        snapshot.read(entry.read) { values ->
            stopIfInterrupted()
            result.read++
            if (!LoadValues.keeps(entry, values)) {
                result.leftOut++
                return@read
            }
            val prepared = LoadValues.prepare(plan, request.mapping.source, entry, values, users)
            if (prepared.legacyId != null && previous?.legacyId == prepared.legacyId) {
                rows++
            } else {
                take()
                previous = prepared
                rows = 1
            }
        }
        take()
        if (batch.isNotEmpty()) write(entry, result, batch)
    }

    private fun stopIfInterrupted() {
        if (Thread.interrupted()) throw InterruptedException("The load was interrupted.")
    }

    private fun idOf(
        entry: PlanEntry,
        legacyId: String,
    ): UUID = request.key.idOf(request.tenantId, entry.entity, legacyId)

    private fun reject(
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
        val fresh = classify(entry, result, rows)
        val ready = resolve(entry, result, fresh)
        if (ready.isNotEmpty()) {
            val failed = writeRows(entry, ready)
            for (row in ready) {
                val rejection = failed[row]
                if (rejection == null) {
                    result.created++
                    report(entry, row)
                } else {
                    reject(entry, result, row, rejection)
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

    // What a row that is in the load map already gets: nothing, or a place in the list (section 9.2). Answers the rows
    // that are new.
    private fun classify(
        entry: PlanEntry,
        result: LoadEntryResult,
        rows: List<PreparedRow>,
    ): List<PreparedRow> {
        val loaded = context.store.map(entry.entity, rows.map { checkNotNull(it.legacyKey) })
        val records = context.unitOfWork.run { context.records.read(entry.writer.recordType, loaded.values.map { it.newId }) }
        return rows.filter { row ->
            val known = loaded[row.legacyKey] ?: return@filter true
            val record = records[known.newId]
            val changedRow = known.hash != row.hash
            // Without versions nobody can tell whether a person changed the record.
            val changedRecord = record?.version != null && known.version != null && record.version != known.version
            when {
                record == null || record.deleted -> {
                    result.deleted++
                    listed += LoadListed(entry.entity, checkNotNull(row.legacyId), "deleted")
                }

                changedRecord -> {
                    keep(entry, result, row, "kept", conflict = changedRow)
                }

                !changedRow -> {
                    result.unchanged++
                }

                else -> {
                    keep(entry, result, row, "not-updatable")
                }
            }
            false
        }
    }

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

    // The new ids of the references, from the map of this tenant, for the records that are there and not deleted. A row
    // whose reference has no record is rejected.
    private fun resolve(
        entry: PlanEntry,
        result: LoadEntryResult,
        rows: List<PreparedRow>,
    ): List<PreparedRow> {
        val targets =
            rows
                .flatMap { it.references }
                .groupBy({ checkNotNull(it.first.target) }, { LegacyIds.sha256(it.second) })
        val ids = HashMap<Pair<String, String>, UUID>()
        for ((target, keys) in targets) {
            val found = context.store.map(target.entity, keys)
            val records = context.unitOfWork.run { context.records.read(target.writer.recordType, found.values.map { it.newId }) }
            for ((key, row) in found) {
                // A reference to a record that is deleted has nothing to point to (section 5.1).
                if (records[row.newId]?.deleted == false) ids[target.entity to key] = row.newId
            }
        }
        return rows.filter { row ->
            var missing: String? = null
            for ((field, legacyId) in row.references) {
                val id = ids[checkNotNull(field.target).entity to LegacyIds.sha256(legacyId)]
                if (id != null) row.values[field.name] = id else missing = field.name
            }
            if (missing != null) reject(entry, result, row, LoadRowException(Codes.UNKNOWN_VALUE, missing))
            missing == null
        }
    }

    // One batch: one transaction with the records and their map rows, each row in a savepoint of its own, so a bad row
    // is rejected alone. Answers the rows that were not written, and why.
    private fun writeRows(
        entry: PlanEntry,
        rows: List<PreparedRow>,
    ): Map<PreparedRow, LoadRowException> =
        context.unitOfWork.runBatch({ true }) { batch ->
            // Inside the work: a batch that the database makes repeat starts again from nothing.
            LoadScope.run { scope ->
                val failed = HashMap<PreparedRow, LoadRowException>()
                batch.item {
                    if (context.store.fingerprint() == null) context.store.storeFingerprint(request.key.fingerprint)
                }
                for (row in rows) {
                    stopIfInterrupted()
                    try {
                        batch.item { create(scope, entry, row) }
                    } catch (
                        @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
                    ) {
                        failed[row] = rejection(failure) ?: throw failure
                    }
                }
                failed
            }
        }

    private fun create(
        scope: LoadScope,
        entry: PlanEntry,
        row: PreparedRow,
    ) {
        val legacyId = checkNotNull(row.legacyId)
        val id = idOf(entry, legacyId)
        val body = bind(entry, row)
        scope.item(id, further = { request.key.idOf(request.tenantId, entry.entity, legacyId, it) }) {
            val target = LoadRecord(id, legacyId)
            target.mayMark = entry.writer.mayMark.toSet()
            target.entities = entities
            val created = entry.writer.createFrom(body, target)
            val record = context.unitOfWork.run { context.records.read(entry.writer.recordType, listOf(created))[created] }
            if (created != id || record == null) {
                throw LoadRefusedException(
                    "The create of ${entry.entity} does not take the id of its record from the load: it must take it from " +
                        "IdGenerator before any other, or set the id it is given.",
                )
            }
            context.store.insert(
                MapRow(
                    entry.entity,
                    checkNotNull(row.legacyKey),
                    legacyId,
                    row.fullKey,
                    id,
                    row.hash,
                    record.version,
                    "created",
                ),
            )
            // The marks of the values, of the module's rules and of a missing owner.
            val owner = if (record.unowned) listOf("no-owner" to "") else emptyList()
            row.written = (row.marks + target.marks + owner).distinct()
            context.store.insertMarks(entry.entity, id, row.written)
            scope.changed.forEach { (changed, versions) -> context.store.follow(changed, versions.from, versions.to) }
        }
    }

    private fun bind(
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

    // Why a row is rejected, or null for what stops the run: a database that is gone, a fault of the program.
    private fun rejection(failure: RuntimeException): LoadRowException? {
        if (SqlVendor.isSerializationFailure(failure)) return null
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

    // A value the database does not take (class 22), an integrity rule (class 23) or a trigger or check that raises.
    private fun refusedByTheDatabase(cause: Throwable): Boolean {
        if (cause is org.hibernate.PropertyValueException) return true
        val failure = cause as? SQLException ?: return false
        val state = failure.sqlState.orEmpty()
        return state.startsWith("22") || state.startsWith("23") || state == "P0001" || state == "45000" ||
            failure.errorCode in MYSQL_VALUE_ERRORS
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

    private companion object {
        const val SERVER_ERRORS = 500

        // MySQL: a value that is no value of its column, a check constraint.
        val MYSQL_VALUE_ERRORS = setOf(1366, 3819)
    }
}
