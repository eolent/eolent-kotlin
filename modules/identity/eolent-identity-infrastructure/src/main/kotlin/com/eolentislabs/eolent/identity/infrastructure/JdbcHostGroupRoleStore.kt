package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.identity.application.HostGroupRoleStore
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** Host roles from groups on plain JDBC. Host-level data: no tenant is involved. */
public class JdbcHostGroupRoleStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : HostGroupRoleStore {
    override fun claim(
        operatorId: UUID,
        groupRoles: String,
        issuedAt: Long,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_host_operator set group_roles = ?, groups_issued_at = ? where id = ? " +
                    "and (groups_issued_at is null or groups_issued_at < ?)",
            ).params(listOf(groupRoles, issuedAt, vendor.uuid(operatorId), issuedAt))
            .update() == 1

    override fun reconciled(operatorId: UUID): String? =
        jdbc
            .sql("select group_roles from eolent_identity_host_operator where id = ? for update")
            .params(listOf(vendor.uuid(operatorId)))
            .query { rs, _ -> rs.getString("group_roles") }
            .list()
            .firstOrNull()

    override fun rolesOf(operatorId: UUID): Set<UUID> =
        jdbc
            .sql("select role_id from eolent_identity_host_role_assignment where operator_id = ? and from_groups = ?")
            .params(listOf(vendor.uuid(operatorId), true))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "role_id")) }
            .list()
            .toSet()

    override fun countHolders(roleId: UUID): Int =
        jdbc
            .sql("select count(*) from eolent_identity_host_role_assignment where role_id = ? and from_groups = ?")
            .params(listOf(vendor.uuid(roleId), true))
            .query(Int::class.java)
            .single()

    override fun add(
        operatorId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean {
        val marked =
            jdbc
                .sql("update eolent_identity_host_role_assignment set from_groups = ? where operator_id = ? and role_id = ?")
                .params(listOf(true, vendor.uuid(operatorId), vendor.uuid(roleId)))
                .update()
        if (marked > 0) return false
        try {
            jdbc
                .sql(
                    "insert into eolent_identity_host_role_assignment (operator_id, role_id, created_at, by_hand, from_groups) " +
                        "values (?, ?, ?, ?, ?)",
                ).params(listOf(vendor.uuid(operatorId), vendor.uuid(roleId), vendor.instant(at), false, true))
                .update()
            return true
        } catch (failure: DataIntegrityViolationException) {
            if (UniqueViolations.read(failure) == null) throw failure
            throw ConcurrencyConflictException()
        }
    }

    override fun remove(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean {
        val key = listOf(vendor.uuid(operatorId), vendor.uuid(roleId))
        val deleted =
            jdbc
                .sql("delete from eolent_identity_host_role_assignment where operator_id = ? and role_id = ? and by_hand = ?")
                .params(key + false)
                .update()
        if (deleted > 0) return true
        jdbc
            .sql("update eolent_identity_host_role_assignment set from_groups = ? where operator_id = ? and role_id = ?")
            .params(listOf<Any?>(false) + key)
            .update()
        return false
    }

    override fun markByHand(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean =
        jdbc
            .sql("update eolent_identity_host_role_assignment set by_hand = ? where operator_id = ? and role_id = ? and by_hand = ?")
            .params(listOf(true, vendor.uuid(operatorId), vendor.uuid(roleId), false))
            .update() > 0
}
