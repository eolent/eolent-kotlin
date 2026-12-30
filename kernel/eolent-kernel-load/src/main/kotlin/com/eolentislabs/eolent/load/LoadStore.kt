package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient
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
                    }.list()
            }.associateBy { it.legacyKey }

    /** The legacy identifier of each record of [entity] that a load made. */
    fun loadedFrom(entity: String): Map<UUID, String> =
        jdbc
            .sql("select new_id, legacy_id from eolent_load_map where tenant_id = ? and entity = ? and state <> ?")
            .params(listOf(tenant(), entity, "merged"))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "new_id")) to rs.getString("legacy_id") }
            .list()
            .toMap()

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

    fun insert(row: MapRow) {
        jdbc
            .sql(
                "insert into eolent_load_map (tenant_id, entity, legacy_key, legacy_id, full_key, new_id, hash, version, " +
                    "state, counted) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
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
                    false,
                ),
            ).update()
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

    /** Marks what loads wrote of [entity] and no audit entry has counted as counted, and answers how many. */
    fun count(entity: String): Int =
        jdbc
            .sql("update eolent_load_map set counted = ? where tenant_id = ? and entity = ? and counted = ?")
            .params(listOf(true, tenant(), entity, false))
            .update()

    private companion object {
        const val CHUNK = 1000
    }
}
