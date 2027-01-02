package com.eolentislabs.eolent.files.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.FilePage
import com.eolentislabs.eolent.files.application.FileRows
import com.eolentislabs.eolent.files.application.FileSort
import com.eolentislabs.eolent.files.application.StoredFile
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

private fun JdbcClient.StatementSpec.args(values: List<Any?>): JdbcClient.StatementSpec = params(values)

/**
 * The file tables on PostgreSQL and MySQL. Every read of the API names the tenant and the record: a file is never found
 * by its id alone. The writes join the transaction of the caller's unit of work.
 */
@Suppress("TooManyFunctions")
public class JdbcFileRows(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : FileRows {
    override fun list(
        tenantId: UUID,
        owner: FileOwner,
        page: FilePage,
    ): List<StoredFile> {
        val column =
            when (page.sort) {
                FileSort.NAME -> "name"
                FileSort.SIZE -> "size"
                FileSort.CREATED_AT -> "created_at"
            }
        val op = if (page.descending) "<" else ">"
        val direction = if (page.descending) "desc" else "asc"
        val values = mutableListOf<Any?>(vendor.uuid(tenantId), owner.type, owner.id)
        var where = "tenant_id = ? and owner_type = ? and owner_id = ?"
        page.after?.let { after ->
            val value: Any =
                when (page.sort) {
                    FileSort.NAME -> after.name
                    FileSort.SIZE -> after.size
                    FileSort.CREATED_AT -> vendor.instant(after.createdAt)!!
                }
            where += " and ($column $op ? or ($column = ? and id $op ?))"
            values.addAll(listOf(value, value, vendor.uuid(after.id)))
        }
        values.add(page.limit)
        return jdbc
            .sql("$SELECT where $where order by $column $direction, id $direction limit ?")
            .args(values)
            .query { rs, _ -> file(rs) }
            .list()
    }

    override fun count(
        tenantId: UUID,
        owner: FileOwner,
    ): Int =
        jdbc
            .sql("select count(*) from eolent_files where tenant_id = ? and owner_type = ? and owner_id = ?")
            .args(listOf(vendor.uuid(tenantId), owner.type, owner.id))
            .query(Int::class.java)
            .single()

    override fun find(
        tenantId: UUID,
        owner: FileOwner,
        id: UUID,
    ): StoredFile? =
        jdbc
            .sql("$SELECT where id = ? and tenant_id = ? and owner_type = ? and owner_id = ?")
            .args(listOf(vendor.uuid(id), vendor.uuid(tenantId), owner.type, owner.id))
            .query { rs, _ -> file(rs) }
            .optional()
            .orElse(null)

    override fun lock(
        tenantId: UUID,
        owner: FileOwner,
        id: UUID,
    ): Boolean =
        jdbc
            .sql("select 1 from eolent_files where id = ? and tenant_id = ? and owner_type = ? and owner_id = ? for update")
            .args(listOf(vendor.uuid(id), vendor.uuid(tenantId), owner.type, owner.id))
            .query(Int::class.java)
            .optional()
            .isPresent

    override fun all(
        tenantId: UUID,
        owner: FileOwner,
    ): List<StoredFile> =
        jdbc
            .sql("$SELECT where tenant_id = ? and owner_type = ? and owner_id = ? order by created_at, id")
            .args(listOf(vendor.uuid(tenantId), owner.type, owner.id))
            .query { rs, _ -> file(rs) }
            .list()

    override fun insert(file: StoredFile) {
        jdbc
            .sql(
                "insert into eolent_files (id, tenant_id, owner_type, owner_id, name, content_type, size, checksum, storage_key, " +
                    "created_at, created_by, created_by_name) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).args(
                listOf(
                    vendor.uuid(file.id),
                    vendor.uuid(file.tenantId),
                    file.ownerType,
                    file.ownerId,
                    file.name,
                    file.contentType,
                    file.size,
                    file.checksum,
                    file.storageKey,
                    vendor.instant(file.createdAt),
                    vendor.uuid(file.createdBy),
                    file.createdByName,
                ),
            ).update()
        jdbc
            .sql("insert into eolent_file_contents (storage_key, removed_at) values (?, null)")
            .args(listOf(file.storageKey))
            .update()
    }

    override fun remove(
        files: List<StoredFile>,
        at: Instant,
    ) {
        for (file in files) {
            jdbc
                .sql(
                    "delete from eolent_files where id = ? and tenant_id = ?",
                ).args(listOf(vendor.uuid(file.id), vendor.uuid(file.tenantId)))
                .update()
            val marked =
                jdbc
                    .sql("update eolent_file_contents set removed_at = ? where storage_key = ?")
                    .args(listOf(vendor.instant(at), file.storageKey))
                    .update()
            // Only after a repair of the database by hand: the content waits its days all the same, and then goes.
            if (marked == 0) {
                jdbc
                    .sql("insert into eolent_file_contents (storage_key, removed_at) values (?, ?)")
                    .args(listOf(file.storageKey, vendor.instant(at)))
                    .update()
            }
        }
    }

    override fun removedContent(
        before: Instant,
        skip: Int,
        limit: Int,
    ): List<String> =
        jdbc
            .sql(
                "select storage_key from eolent_file_contents where removed_at is not null and removed_at < ? " +
                    "order by removed_at, storage_key limit ? offset ?",
            ).args(listOf(vendor.instant(before), limit, skip))
            .query { rs, _ -> rs.getString(1) }
            .list()

    override fun forgetContent(keys: Collection<String>) {
        if (keys.isEmpty()) return
        jdbc
            .sql("delete from eolent_file_contents where storage_key in (${keys.joinToString(",") { "?" }})")
            .args(keys.toList())
            .update()
    }

    override fun knowsAnyContent(): Boolean =
        jdbc.sql("select count(*) from (select 1 from eolent_file_contents limit 1) c").query(Int::class.java).single() > 0

    override fun knownContent(keys: Collection<String>): Set<String> =
        if (keys.isEmpty()) {
            emptySet()
        } else {
            jdbc
                .sql("select storage_key from eolent_file_contents where storage_key in (${keys.joinToString(",") { "?" }})")
                .args(keys.toList())
                .query { rs, _ -> rs.getString(1) }
                .set()
        }

    private fun file(rs: ResultSet): StoredFile =
        StoredFile(
            id = checkNotNull(vendor.uuid(rs, "id")),
            tenantId = checkNotNull(vendor.uuid(rs, "tenant_id")),
            ownerType = rs.getString("owner_type"),
            ownerId = rs.getString("owner_id"),
            name = rs.getString("name"),
            contentType = rs.getString("content_type"),
            size = rs.getLong("size"),
            checksum = rs.getString("checksum"),
            storageKey = rs.getString("storage_key"),
            createdAt = checkNotNull(vendor.instant(rs, "created_at")),
            createdBy = vendor.uuid(rs, "created_by"),
            createdByName = rs.getString("created_by_name"),
        )

    private companion object {
        const val SELECT =
            "select id, tenant_id, owner_type, owner_id, name, content_type, size, checksum, storage_key, created_at, created_by, " +
                "created_by_name from eolent_files"
    }
}
