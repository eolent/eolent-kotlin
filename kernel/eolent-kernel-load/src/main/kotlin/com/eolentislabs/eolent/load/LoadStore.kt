package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.loading.RecordChange
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.util.UUID

/** One old row in the load map (hub `spec/load.md` section 9.1): which record of which entity it became. */
internal data class MapRow(
    val entity: String,
    val legacyKey: String,
    val legacyId: String,
    val fullKey: String?,
    val newId: UUID,
    val hash: String,
    /** The version of the record after the last write of a load; null for an entity without versions. */
    val version: String?,
    val state: String,
)

/**
 * The tables of a load. Plain JDBC on the transaction's own connection, so a row is written with its record; every
 * statement names the tenant of the current scope itself.
 */
@Suppress("TooManyFunctions")
internal class LoadStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    fun fingerprint(): String? =
        jdbc
            .sql("select fingerprint from eolent_load_key where id = 1")
            .query(String::class.java)
            .optional()
            .orElse(null)

    fun storeFingerprint(fingerprint: String) {
        jdbc.sql("insert into eolent_load_key (id, fingerprint) values (1, ?)").params(listOf(fingerprint)).update()
    }

    fun map(
        entity: String,
        keys: Collection<String>,
    ): Map<String, MapRow> =
        keys
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql(
                        "select legacy_key, legacy_id, full_key, new_id, hash, version, state from eolent_load_map " +
                            "where tenant_id = ? and entity = ? and legacy_key in (${wanted.joinToString { "?" }})",
                    ).params(listOf(tenant(), entity) + wanted)
                    .query { rs, _ ->
                        read(entity, rs)
                    }.list()
            }.associateBy { it.legacyKey }

    private fun read(
        entity: String,
        rs: ResultSet,
    ): MapRow =
        MapRow(
            entity,
            rs.getString("legacy_key"),
            rs.getString("legacy_id"),
            rs.getString("full_key"),
            checkNotNull(vendor.uuid(rs, "new_id")),
            rs.getString("hash"),
            rs.getString("version"),
            rs.getString("state"),
        )

    /** The legacy identifier of each of [ids] that a load made, merged rows apart. */
    fun loadedFrom(
        entity: String,
        ids: Collection<UUID>,
    ): Map<UUID, String> = byRecords(entity, ids).filter { it.state != "merged" }.associate { it.newId to it.legacyId }

    /** The rows of the records [ids]. */
    fun byRecords(
        entity: String,
        ids: Collection<UUID>,
    ): List<MapRow> =
        ids
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql(
                        "$SELECT where tenant_id = ? and entity = ? and new_id in (${wanted.joinToString { "?" }})",
                    ).params(listOf(tenant(), entity) + wanted.map { vendor.uuid(it) })
                    .query { rs, _ -> read(entity, rs) }
                    .list()
            }.filterNotNull()

    /** The rows with these keys. */
    fun byKeys(
        entity: String,
        keys: Collection<String>,
    ): List<MapRow> =
        keys
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql("$SELECT where tenant_id = ? and entity = ? and legacy_key in (${wanted.joinToString { "?" }})")
                    .params(listOf(tenant(), entity) + wanted)
                    .query { rs, _ -> read(entity, rs) }
                    .list()
            }.filterNotNull()

    /** The rows that were merged into another. */
    fun mergedRows(entity: String): List<MapRow> =
        jdbc
            .sql("$SELECT where tenant_id = ? and entity = ? and state = ?")
            .params(listOf(tenant(), entity, "merged"))
            .query { rs, _ -> read(entity, rs) }
            .list()
            .filterNotNull()

    /**
     * The merged rows of [entity] whose legacy identifier starts with [prefix], at most [limit] of them after the key
     * [after]. The match can be one without case, so the caller compares again.
     */
    fun mergedPage(
        entity: String,
        prefix: String,
        after: String,
        limit: Int,
    ): List<MapRow> =
        jdbc
            .sql(
                "$SELECT where tenant_id = ? and entity = ? and state = ? and legacy_id like ? escape '!' " +
                    "and legacy_key > ? order by legacy_key limit $limit",
            ).params(listOf(tenant(), entity, "merged", prefix.replace(LIKE, "!$0") + "%", after))
            .query { rs, _ -> read(entity, rs) }
            .list()
            .filterNotNull()

    fun insertMarks(
        entity: String,
        id: UUID,
        marks: List<Pair<String, String>>,
    ) {
        for ((code, field) in marks) {
            jdbc
                .sql("insert into eolent_load_mark (tenant_id, entity, record_id, code, field) values (?, ?, ?, ?, ?)")
                .params(listOf(tenant(), entity, vendor.uuid(id), code, field))
                .update()
        }
    }

    /** The map rows of a batch in as few statements as they fit. */
    fun insertAll(rows: List<MapRow>) {
        rows.chunked(INSERTED).forEach { wanted ->
            jdbc
                .sql(
                    "insert into eolent_load_map (tenant_id, entity, legacy_key, legacy_id, full_key, new_id, hash, version, " +
                        "state, counted) values ${wanted.joinToString { "(?, ?, ?, ?, ?, ?, ?, ?, ?, ?)" }}",
                ).params(wanted.flatMap { values(it, counted = false) })
                .update()
        }
    }

    /** The marks of a batch, likewise; each with its entity and record. */
    fun insertAllMarks(marks: List<MarkRow>) {
        marks.chunked(INSERTED).forEach { wanted ->
            jdbc
                .sql(
                    "insert into eolent_load_mark (tenant_id, entity, record_id, code, field) " +
                        "values ${wanted.joinToString { "(?, ?, ?, ?, ?)" }}",
                ).params(wanted.flatMap { listOf(tenant(), it.entity, vendor.uuid(it.id), it.code, it.field) })
                .update()
        }
    }

    private fun values(
        row: MapRow,
        counted: Boolean,
    ): List<Any?> =
        listOf(
            tenant(),
            row.entity,
            row.legacyKey,
            row.legacyId,
            row.fullKey,
            vendor.uuid(row.newId),
            row.hash,
            row.version,
            row.state,
            counted,
        )

    fun insert(
        row: MapRow,
        counted: Boolean = false,
    ) {
        jdbc
            .sql(
                "insert into eolent_load_map (tenant_id, entity, legacy_key, legacy_id, full_key, new_id, hash, version, " +
                    "state, counted) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(values(row, counted))
            .update()
    }

    /** The map follows a write that the load made to the record [id]; a version that no longer matched stays. */
    fun follow(
        id: UUID,
        from: String,
        to: String,
    ) {
        jdbc
            .sql("update eolent_load_map set version = ? where tenant_id = ? and new_id = ? and version = ?")
            .params(listOf(to, tenant(), vendor.uuid(id), from))
            .update()
    }

    /** [follow] for every record that a batch changed, in as few statements as they fit. */
    fun follow(changes: Map<UUID, RecordChange>) {
        changes.entries.chunked(INSERTED).forEach { wanted ->
            val cases = wanted.joinToString(" ") { "when new_id = ? and version = ? then ?" }
            jdbc
                .sql(
                    "update eolent_load_map set version = case $cases else version end " +
                        "where tenant_id = ? and new_id in (${wanted.joinToString { "?" }})",
                ).params(
                    wanted.flatMap { listOf(vendor.uuid(it.key), it.value.from, it.value.to) } +
                        tenant() + wanted.map { vendor.uuid(it.key) },
                ).update()
        }
    }

    /** Every row of [entity], read page by page: the map is as large as the load. */
    fun rows(
        entity: String,
        row: (MapRow) -> Unit,
    ) {
        var after = ""
        while (true) {
            val page =
                jdbc
                    .sql("$SELECT where tenant_id = ? and entity = ? and legacy_key > ? order by legacy_key limit $PAGE")
                    .params(listOf(tenant(), entity, after))
                    .query { rs, _ -> read(entity, rs) }
                    .list()
                    .filterNotNull()
            page.forEach(row)
            if (page.size < PAGE) return
            after = page.last().legacyKey
        }
    }

    fun insertTombstone(
        entity: String,
        key: String,
        recordId: UUID?,
    ) {
        jdbc
            .sql("insert into eolent_load_tombstone (tenant_id, entity, legacy_key, record_id) values (?, ?, ?, ?)")
            .params(listOf(tenant(), entity, key, recordId?.let(vendor::uuid)))
            .update()
    }

    /** The keys of [keys] whose record was erased, with what the erasure left behind, where that is known. */
    fun erasedRecords(
        entity: String,
        keys: Collection<String>,
    ): Map<String, UUID?> =
        keys
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql(
                        "select legacy_key, record_id from eolent_load_tombstone " +
                            "where tenant_id = ? and entity = ? and legacy_key in (${wanted.joinToString { "?" }})",
                    ).params(listOf(tenant(), entity) + wanted)
                    .query { rs, _ -> rs.getString("legacy_key") to vendor.uuid(rs, "record_id") }
                    .list()
                    .filterNotNull()
            }.toMap()

    /** The records of [ids] that other rows were merged into. */
    fun held(
        entity: String,
        ids: Collection<UUID>,
    ): Set<UUID> =
        ids
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql(
                        "select new_id from eolent_load_map where tenant_id = ? and entity = ? and state = ? " +
                            "and new_id in (${wanted.joinToString { "?" }})",
                    ).params(listOf(tenant(), entity, "merged") + wanted.map { vendor.uuid(it) })
                    .query { rs, _ -> checkNotNull(vendor.uuid(rs, "new_id")) }
                    .list()
            }.filterNotNull()
            .toSet()

    /** The keys of [keys] whose record was erased. */
    fun tombstones(
        entity: String,
        keys: Collection<String>,
    ): Set<String> =
        keys
            .distinct()
            .chunked(CHUNK)
            .flatMap { wanted ->
                jdbc
                    .sql(
                        "select legacy_key from eolent_load_tombstone " +
                            "where tenant_id = ? and entity = ? and legacy_key in (${wanted.joinToString { "?" }})",
                    ).params(listOf(tenant(), entity) + wanted)
                    .query(String::class.java)
                    .list()
                    .filterNotNull()
            }.toSet()

    /** The marks of a record: code and field of each. */
    fun marks(
        entity: String,
        id: UUID,
    ): List<Pair<String, String>> =
        jdbc
            .sql("select code, field from eolent_load_mark where tenant_id = ? and entity = ? and record_id = ?")
            .params(listOf(tenant(), entity, vendor.uuid(id)))
            .query { rs, _ -> rs.getString("code") to rs.getString("field") }
            .list()
            .filterNotNull()

    fun deleteMarks(
        entity: String,
        id: UUID,
        keep: String?,
    ) {
        jdbc
            .sql("delete from eolent_load_mark where tenant_id = ? and entity = ? and record_id = ? and code <> ?")
            .params(listOf(tenant(), entity, vendor.uuid(id), keep.orEmpty()))
            .update()
    }

    fun deleteMark(
        entity: String,
        id: UUID,
        mark: Pair<String, String>,
    ) {
        jdbc
            .sql("delete from eolent_load_mark where tenant_id = ? and entity = ? and record_id = ? and code = ? and field = ?")
            .params(listOf(tenant(), entity, vendor.uuid(id), mark.first, mark.second))
            .update()
    }

    /** The row after an update of its record: the next audit entry counts it again. */
    fun updated(
        entity: String,
        key: String,
        hash: String,
        version: String?,
        state: String,
    ) {
        jdbc
            .sql(
                "update eolent_load_map set hash = ?, version = ?, state = ?, counted = ? " +
                    "where tenant_id = ? and entity = ? and legacy_key = ?",
            ).params(listOf(hash, version, state, false, tenant(), entity, key))
            .update()
    }

    /** The row after the second pass. */
    fun finished(
        entity: String,
        key: String,
        version: String?,
        state: String,
    ) {
        jdbc
            .sql("update eolent_load_map set version = ?, state = ? where tenant_id = ? and entity = ? and legacy_key = ?")
            .params(listOf(version, state, tenant(), entity, key))
            .update()
    }

    /** Where the load from [source] stands; null before its first run. */
    fun state(source: String): StateRow? =
        jdbc
            .sql(
                "select run, finished, checked_run, checked_mapping, passed, closed, outcome from eolent_load_state " +
                    "where tenant_id = ? and source = ?",
            ).params(listOf(tenant(), source))
            .query { rs, _ ->
                StateRow(
                    rs.getInt("run"),
                    rs.getBoolean("finished"),
                    rs.getInt("checked_run").takeUnless { rs.wasNull() },
                    rs.getString("checked_mapping"),
                    rs.getBoolean("passed"),
                    rs.getBoolean("closed"),
                    rs.getString("outcome"),
                )
            }.optional()
            .orElse(null)

    /** A run starts to write: an earlier check no longer says anything about the database. */
    fun begin(source: String) {
        val updated =
            jdbc
                .sql(
                    "update eolent_load_state set run = run + 1, finished = ?, closed = ? where tenant_id = ? and source = ?",
                ).params(listOf(false, false, tenant(), source))
                .update()
        if (updated == 0) {
            jdbc
                .sql(
                    "insert into eolent_load_state (tenant_id, source, run, finished, passed, closed) values (?, ?, 1, ?, ?, ?)",
                ).params(listOf(tenant(), source, false, false, false))
                .update()
        }
    }

    /** The run ended: what it did, and a line for each old row it has something to say about. */
    fun finish(
        source: String,
        outcome: String,
        lines: List<LineRow>,
    ) {
        jdbc.sql("delete from eolent_load_line where tenant_id = ? and source = ?").params(listOf(tenant(), source)).update()
        lines.forEachIndexed { number, line ->
            jdbc
                .sql(
                    "insert into eolent_load_line (tenant_id, source, number, kind, entity, legacy_key, legacy_id, field, code) " +
                        "values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                ).params(
                    listOf(
                        tenant(),
                        source,
                        number,
                        line.kind,
                        line.entity,
                        LegacyIds.sha256(line.legacyId),
                        line.legacyId,
                        line.field,
                        line.code,
                    ),
                ).update()
        }
        jdbc
            .sql("update eolent_load_state set finished = ?, outcome = ? where tenant_id = ? and source = ?")
            .params(listOf(true, outcome, tenant(), source))
            .update()
    }

    fun lines(source: String): List<LineRow> =
        jdbc
            .sql(
                "select kind, entity, legacy_id, field, code from eolent_load_line " +
                    "where tenant_id = ? and source = ? order by number",
            ).params(listOf(tenant(), source))
            .query { rs, _ ->
                LineRow(
                    rs.getString("kind"),
                    rs.getString("entity"),
                    rs.getString("legacy_id"),
                    rs.getString("field"),
                    rs.getString("code"),
                )
            }.list()
            .filterNotNull()

    fun checked(
        source: String,
        run: Int,
        mapping: String,
        passed: Boolean,
    ) {
        jdbc
            .sql("update eolent_load_state set checked_run = ?, checked_mapping = ?, passed = ? where tenant_id = ? and source = ?")
            .params(listOf(run, mapping, passed, tenant(), source))
            .update()
    }

    fun close(source: String) {
        jdbc
            .sql("update eolent_load_state set closed = ? where tenant_id = ? and source = ?")
            .params(listOf(true, tenant(), source))
            .update()
    }

    /** Every mark of the tenant. */
    fun allMarks(): List<MarkRow> =
        jdbc
            .sql("select entity, record_id, code, field from eolent_load_mark where tenant_id = ?")
            .params(listOf(tenant()))
            .query { rs, _ ->
                MarkRow(rs.getString("entity"), checkNotNull(vendor.uuid(rs, "record_id")), rs.getString("code"), rs.getString("field"))
            }.list()
            .filterNotNull()

    /** Marks what loads wrote of [entity] and no audit entry has counted as counted, and answers how many. */
    fun count(entity: String): Int =
        jdbc
            .sql("update eolent_load_map set counted = ? where tenant_id = ? and entity = ? and counted = ?")
            .params(listOf(true, tenant(), entity, false))
            .update()

    private companion object {
        const val CHUNK = 1000
        const val INSERTED = 200

        // What `like` reads as more than itself, and the escape.
        val LIKE = Regex("[!%_]")
        const val PAGE = 5000
        const val SELECT = "select legacy_key, legacy_id, full_key, new_id, hash, version, state from eolent_load_map"
    }
}

internal class StateRow(
    /** The number of the last run that wrote. */
    val run: Int,
    val finished: Boolean,
    val checkedRun: Int?,
    val checkedMapping: String?,
    val passed: Boolean,
    val closed: Boolean,
    val outcome: String?,
)

/** One line of what the last run said about an old row. */
internal class LineRow(
    /** `rejected`, `conflict` or `listed`. */
    val kind: String,
    val entity: String,
    val legacyId: String,
    val field: String,
    val code: String,
)

internal class MarkRow(
    val entity: String,
    val id: UUID,
    val code: String,
    val field: String,
)
