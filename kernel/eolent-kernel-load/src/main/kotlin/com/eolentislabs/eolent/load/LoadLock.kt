package com.eolentislabs.eolent.load

import com.eolentislabs.eolent.data.SqlVendor
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * One run works on a tenant at a time (hub `spec/load.md` section 2): a lock of a database session of its own, which the
 * database gives up by itself when the process is killed.
 */
internal class LoadLock private constructor(
    private val connection: Connection,
    private val vendor: SqlVendor,
    private val name: String,
) : AutoCloseable {
    override fun close() {
        try {
            ask(connection, if (vendor == SqlVendor.MYSQL) "SELECT RELEASE_LOCK(?)" else RELEASE, name)
        } catch (
            @Suppress("SwallowedException") gone: SQLException,
        ) {
            // The connection is gone, and the lock with it.
        } finally {
            // Whatever the release met: a connection that stays open would keep the lock.
            connection.close()
        }
    }

    companion object {
        private const val RELEASE = "SELECT pg_advisory_unlock(hashtextextended(?, 0))"

        // MySQL's names are of the whole server and at most 64 characters, so the database is part of a hash.
        private const val MYSQL_NAME_HASH = 40

        fun take(
            dataSource: DataSource,
            vendor: SqlVendor,
            tenantId: UUID,
        ): LoadLock {
            val connection = dataSource.connection
            var taken = false
            try {
                connection.autoCommit = true
                val name =
                    if (vendor == SqlVendor.MYSQL) {
                        "eolent-load:" + LegacyIds.sha256("${connection.catalog}:$tenantId").take(MYSQL_NAME_HASH)
                    } else {
                        "eolent-load:$tenantId"
                    }
                val sql = if (vendor == SqlVendor.MYSQL) "SELECT GET_LOCK(?, 0)" else "SELECT pg_try_advisory_lock(hashtextextended(?, 0))"
                taken = ask(connection, sql, name)
                if (!taken) throw LoadRefusedException("Another run of a load works on this tenant.")
                return LoadLock(connection, vendor, name)
            } finally {
                if (!taken) connection.close()
            }
        }

        private fun ask(
            connection: Connection,
            sql: String,
            name: String,
        ): Boolean =
            connection.prepareStatement(sql).use { statement ->
                statement.setString(1, name)
                statement.executeQuery().use { it.next() && it.getBoolean(1) }
            }
    }
}
