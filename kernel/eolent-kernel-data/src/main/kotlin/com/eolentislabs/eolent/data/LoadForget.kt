package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.loading.LoadErasure
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.DeletionHandler
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import jakarta.persistence.EntityManagerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import java.util.UUID

/**
 * [LoadErasure] over the tables of a load. Plain JDBC on the transaction's own connection, so it is saved or rolled back
 * with the erasure itself.
 */
public class JdbcLoadErasure(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : LoadErasure {
    override fun forget(
        entity: String,
        recordId: UUID,
    ) {
        val tenant = vendor.uuid(TenantContext.requireTenantId())
        val record = vendor.uuid(recordId)
        jdbc
            .sql(
                "insert into eolent_load_tombstone (tenant_id, entity, legacy_key, record_id) " +
                    "select m.tenant_id, m.entity, m.legacy_key, m.new_id from eolent_load_map m " +
                    "where m.tenant_id = ? and m.entity = ? and m.new_id = ? and not exists (" +
                    "select 1 from eolent_load_tombstone t where t.tenant_id = m.tenant_id and t.entity = m.entity " +
                    "and t.legacy_key = m.legacy_key)",
            ).params(listOf(tenant, entity, record))
            .update()
        jdbc
            .sql(
                "delete from eolent_load_line where tenant_id = ? and entity = ? and legacy_key in (" +
                    "select m.legacy_key from eolent_load_map m where m.tenant_id = ? and m.entity = ? and m.new_id = ?)",
            ).params(listOf(tenant, entity, tenant, entity, record))
            .update()
        // The rows that say which old files the record has already: its files do not come back, as its row does not.
        jdbc
            .sql("delete from eolent_load_map where tenant_id = ? and entity = ? and new_id = ?")
            .params(listOf(tenant, "file:$entity", record))
            .update()
        val forgotten =
            jdbc
                .sql("delete from eolent_load_map where tenant_id = ? and entity = ? and new_id = ?")
                .params(listOf(tenant, entity, record))
                .update()
        // A passed check no longer holds: the new side has a record less than it saw, and close reads its verdict.
        if (forgotten > 0) {
            jdbc.sql("update eolent_load_state set passed = ? where tenant_id = ?").params(listOf(false, tenant)).update()
        }
        jdbc
            .sql("delete from eolent_load_mark where tenant_id = ? and entity = ? and record_id = ?")
            .params(listOf(tenant, entity, record))
            .update()
    }
}

/**
 * The marks of a record that is deleted for good go with it (hub `spec/load.md` section 5.2), and so do the load map's
 * rows of its old files, whose `new_id` is the record; the files module removes the files themselves.
 */
internal class LoadMarkPurge(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
    private val factory: () -> EntityManagerFactory,
) : DeletionHandler {
    override fun deleted(
        deleted: List<Any>,
        outbox: Outbox,
    ) {
        val tenant = TenantContext.currentTenantId ?: return
        val util = factory().persistenceUnitUtil
        deleted.mapNotNull { util.getIdentifier(it) as? UUID }.chunked(CHUNK).forEach { ids ->
            jdbc
                .sql("delete from eolent_load_mark where tenant_id = ? and record_id in (${ids.joinToString { "?" }})")
                .params(listOf(vendor.uuid(tenant)) + ids.map { vendor.uuid(it) })
                .update()
            jdbc
                .sql(
                    "delete from eolent_load_map where tenant_id = ? and new_id in (${ids.joinToString { "?" }}) " +
                        "and entity like 'file:%'",
                ).params(listOf(vendor.uuid(tenant)) + ids.map { vendor.uuid(it) })
                .update()
        }
    }

    private companion object {
        const val CHUNK = 1000
    }
}
