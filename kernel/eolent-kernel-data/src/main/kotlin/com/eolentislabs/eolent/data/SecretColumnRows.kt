package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.secrets.RecordSecrets
import com.eolentislabs.eolent.kernel.secrets.SecretColumn
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/** What a pass over a secret column did: values written again, and values no purpose can read (left as they are). */
public data class SecretColumnResult(
    val rewritten: Int,
    val unreadable: Int,
)

/** The values of a secret column that are not on the record purpose: only a legacy purpose reads them, or none. */
public data class SecretColumnCount(
    val legacy: Int,
    val unreadable: Int,
)

/**
 * Reads and rewrites the rows of a [SecretColumn] (hub `spec/settings.md` section 2a). Rows are paged by their id, at
 * most [batchSize] at a time, so memory stays small however many there are, and a run that stops can be repeated: a
 * rewritten row is left alone next time. A value is written only if it is still the one that was read, so a change made
 * meanwhile wins, and the row's version does not change, since its value did not. A store that updates a row as a whole
 * must therefore leave the secret columns out unless it sets the secret.
 */
public class SecretColumnRows(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val secrets: RecordSecrets,
    private val batchSize: Int = BATCH,
) {
    /**
     * Rewrites every value of [column] that is on a legacy purpose or an old key: for a tenant-scoped column the rows of
     * [tenantId], for a host column all rows ([tenantId] null).
     */
    public fun reencrypt(
        column: SecretColumn,
        tenantId: UUID?,
        beforeRow: () -> Unit = {},
    ): SecretColumnResult {
        require((tenantId != null) == column.tenantScoped) {
            "The secret column ${column.table}.${column.column} is re-encrypted " +
                if (column.tenantScoped) "per tenant: name the tenant." else "by the host: name no tenant."
        }
        var rewritten = 0
        var unreadable = 0
        for ((id, text) in rows(column, tenantId)) {
            beforeRow()
            val reading = secrets.read(column, id, text)
            if (reading == null) {
                unreadable++
                logger.log(
                    System.Logger.Level.WARNING,
                    "The secret ${column.module}.${column.entity}.${column.property} of record $id cannot be decrypted; " +
                        "it is left as it is",
                )
            } else if (reading.needsReencryption && replace(column, id, text, secrets.protect(column, id, reading.value))) {
                rewritten++
            }
        }
        return SecretColumnResult(rewritten, unreadable)
    }

    /**
     * Counts the values of [column] of every tenant that are not on the record purpose, suspended tenants too: the count
     * is the evidence for removing a legacy purpose. It changes nothing.
     */
    public fun countLegacy(column: SecretColumn): SecretColumnCount {
        var legacy = 0
        var unreadable = 0
        for ((id, text) in rows(column, null)) {
            val reading = secrets.read(column, id, text)
            if (reading == null) {
                unreadable++
            } else if (reading.legacy) {
                legacy++
            }
        }
        return SecretColumnCount(legacy, unreadable)
    }

    // Keyset paging on the id: each page starts after the last id seen, in the database's order.
    private fun rows(
        column: SecretColumn,
        tenantId: UUID?,
    ): Sequence<Pair<UUID, String>> =
        sequence {
            var last: UUID? = null
            do {
                val where = mutableListOf("${column.column} is not null", "${column.column} <> ''")
                val args = mutableListOf<Any?>()
                if (tenantId != null) {
                    where += "${column.tenantColumn} = ?"
                    args += vendor.uuid(tenantId)
                }
                if (last != null) {
                    where += "${column.idColumn} > ?"
                    args += vendor.uuid(last)
                }
                val page =
                    jdbc
                        .sql(
                            "select ${column.idColumn}, ${column.column} from ${column.table} " +
                                "where ${where.joinToString(" and ")} order by ${column.idColumn} limit ?",
                        ).params(args + batchSize)
                        .query { rs, _ -> checkNotNull(vendor.uuid(rs, column.idColumn)) to rs.getString(column.column) }
                        .list()
                yieldAll(page)
                last = page.lastOrNull()?.first
            } while (page.size == batchSize)
        }

    private fun replace(
        column: SecretColumn,
        id: UUID,
        old: String,
        replacement: String,
    ): Boolean =
        jdbc
            .sql("update ${column.table} set ${column.column} = ? where ${column.idColumn} = ? and ${column.column} = ?")
            .params(listOf(replacement, vendor.uuid(id), old))
            .update() == 1

    private companion object {
        const val BATCH = 200
        val logger: System.Logger = System.getLogger(SecretColumnRows::class.java.name)
    }
}
