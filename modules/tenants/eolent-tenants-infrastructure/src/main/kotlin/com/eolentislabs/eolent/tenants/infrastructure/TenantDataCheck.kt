package com.eolentislabs.eolent.tenants.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID
import javax.sql.DataSource

/**
 * Finds tenant ids that rows of the database carry but that no tenant of the tenants module has. After the move of a
 * database from `single` to `multi`, that is the former built-in tenant whose id the tenants seed did not take.
 *
 * It looks at every table with a `tenant_id` column, except the tenants module's own, and ignores the nil UUID that
 * host rows carry.
 */
public class TenantDataCheck(
    private val dataSource: DataSource,
    private val vendor: SqlVendor,
) {
    /** The tenant ids of rows that are not tenants of the tenants module (at most [LIMIT]), sorted. */
    public fun unknownTenantIds(): List<UUID> {
        val jdbc = JdbcClient.create(dataSource)
        val nil = vendor.uuid(NIL)
        return tablesWithTenantId()
            .flatMap { table ->
                jdbc
                    .sql(
                        "select distinct t.tenant_id from $table t where t.tenant_id <> ? " +
                            "and not exists (select 1 from eolent_tenant x where x.id = t.tenant_id)",
                    ).param(nil)
                    .query { rs, _ -> checkNotNull(vendor.uuid(rs, "tenant_id")) }
                    .list()
            }.distinct()
            .sorted()
            .take(LIMIT)
    }

    private fun tablesWithTenantId(): List<String> =
        dataSource.connection.use { connection ->
            val tables = mutableListOf<String>()
            connection.metaData.getColumns(connection.catalog, connection.schema, null, "tenant_id").use { rs ->
                while (rs.next()) {
                    val name = rs.getString("TABLE_NAME")
                    if (name.startsWith("eolent_tenant")) continue
                    tables += name
                }
            }
            tables.distinct().sorted()
        }

    private companion object {
        val NIL = UUID(0, 0)
        const val LIMIT = 10
    }
}
