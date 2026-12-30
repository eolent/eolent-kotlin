package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.numbering.SequenceAdmin
import com.eolentislabs.eolent.kernel.numbering.SequenceKeys
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient

/**
 * The gap-free sequences of the tenants, in `eolent_sequence` (one row per tenant and key). The unit of work takes the
 * next counter in the transaction that saves the numbered entity: the statement that advances the counter locks its row
 * until the transaction ends, so concurrent savers of one series queue up, and a save that fails rolls the counter back,
 * so no number is lost. Plain JDBC: every statement names the tenant of the current scope itself.
 */
public class JdbcSequences(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : SequenceAdmin {
    override fun ensure(
        key: String,
        first: Long,
    ) {
        SequenceKeys.requireValid(key)
        val tenant = TenantContext.requireTenantId()
        val sql =
            when (vendor) {
                SqlVendor.POSTGRESQL -> {
                    "insert into eolent_sequence (tenant_id, seq_key, start_value, next_value) values (?, ?, ?, ?) " +
                        "on conflict (tenant_id, seq_key) do nothing"
                }

                // Not INSERT IGNORE, which would hide other errors too.
                SqlVendor.MYSQL -> {
                    "insert into eolent_sequence (tenant_id, seq_key, start_value, next_value) values (?, ?, ?, ?) " +
                        "on duplicate key update seq_key = seq_key"
                }
            }
        jdbc.sql(sql).args(vendor.uuid(tenant), key, first, first).update()
    }

    override fun raise(
        key: String,
        last: Long,
    ) {
        require(last < Long.MAX_VALUE) { "A sequence cannot be raised to the largest number." }
        ensure(key)
        jdbc
            .sql("update eolent_sequence set next_value = ? where tenant_id = ? and seq_key = ? and next_value <= ?")
            .args(last + 1, vendor.uuid(TenantContext.requireTenantId()), key, last)
            .update()
    }

    override fun last(key: String): Long? {
        SequenceKeys.requireValid(key)
        return jdbc
            .sql("select start_value, next_value from eolent_sequence where tenant_id = ? and seq_key = ?")
            .args(vendor.uuid(TenantContext.requireTenantId()), key)
            .query { rs, _ -> rs.getLong("start_value") to rs.getLong("next_value") }
            .optional()
            .orElse(null)
            ?.let { (first, next) -> if (next == first) null else next - 1 }
    }

    /**
     * Takes the next counter of [key] in the active transaction, which keeps the row locked until it ends.
     *
     * @throws IllegalStateException the sequence was never created ([ensure]).
     */
    internal fun next(key: String): Long {
        SequenceKeys.requireValid(key)
        val tenant = vendor.uuid(TenantContext.requireTenantId())
        val advanced =
            jdbc
                .sql("update eolent_sequence set next_value = next_value + 1 where tenant_id = ? and seq_key = ?")
                .args(tenant, key)
                .update()
        check(advanced == 1) { "The sequence \"$key\" does not exist in this tenant; create it with SequenceAdmin.ensure first." }
        // The row is locked by the update, so this reads this transaction's own value.
        return jdbc
            .sql("select next_value from eolent_sequence where tenant_id = ? and seq_key = ?")
            .args(tenant, key)
            .query(Long::class.java)
            .single() - 1
    }
}
