package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.identity.application.GroupRoleStore
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.time.Instant
import java.util.UUID

/** Assignments from groups on plain JDBC: every statement names the tenant of the scope. */
public class JdbcGroupRoleStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : GroupRoleStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun claim(
        principalId: UUID,
        groupRoles: String,
        issuedAt: Long,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_principal set group_roles = ?, groups_issued_at = ? where tenant_id = ? and id = ? " +
                    "and (groups_issued_at is null or groups_issued_at < ?)",
            ).params(listOf(groupRoles, issuedAt, tenant(), vendor.uuid(principalId), issuedAt))
            .update() == 1

    override fun reconciled(principalId: UUID): String? =
        jdbc
            .sql("select group_roles from eolent_identity_principal where tenant_id = ? and id = ? for update")
            .params(listOf(tenant(), vendor.uuid(principalId)))
            .query { rs, _ -> rs.getString("group_roles") }
            .list()
            .firstOrNull()

    override fun rolesOf(principalId: UUID): Set<UUID> =
        jdbc
            .sql("select role_id from eolent_identity_role_assignment where tenant_id = ? and principal_id = ? and from_groups = ?")
            .params(listOf(tenant(), vendor.uuid(principalId), true))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "role_id")) }
            .list()
            .toSet()

    override fun countHolders(roleId: UUID): Int =
        jdbc
            .sql("select count(*) from eolent_identity_role_assignment where tenant_id = ? and role_id = ? and from_groups = ?")
            .params(listOf(tenant(), vendor.uuid(roleId), true))
            .query(Int::class.java)
            .single()

    override fun add(
        principalId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean {
        val marked =
            jdbc
                .sql("update eolent_identity_role_assignment set from_groups = ? where tenant_id = ? and principal_id = ? and role_id = ?")
                .params(listOf(true, tenant(), vendor.uuid(principalId), vendor.uuid(roleId)))
                .update()
        if (marked > 0) return false
        try {
            jdbc
                .sql(
                    "insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at, by_hand, from_groups) " +
                        "values (?, ?, ?, ?, ?, ?)",
                ).params(listOf(vendor.uuid(principalId), vendor.uuid(roleId), tenant(), vendor.instant(at), false, true))
                .update()
            return true
        } catch (failure: DataIntegrityViolationException) {
            // Given in parallel: the change is repeated from a fresh read.
            if (UniqueViolations.read(failure) == null) throw failure
            throw ConcurrencyConflictException()
        }
    }

    override fun remove(
        principalId: UUID,
        roleId: UUID,
    ): Boolean {
        val key = listOf(tenant(), vendor.uuid(principalId), vendor.uuid(roleId))
        val deleted =
            jdbc
                .sql("delete from eolent_identity_role_assignment where tenant_id = ? and principal_id = ? and role_id = ? and by_hand = ?")
                .params(key + false)
                .update()
        if (deleted > 0) return true
        jdbc
            .sql("update eolent_identity_role_assignment set from_groups = ? where tenant_id = ? and principal_id = ? and role_id = ?")
            .params(listOf<Any?>(false) + key)
            .update()
        return false
    }

    override fun markByHand(
        principalId: UUID,
        roleId: UUID,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_role_assignment set by_hand = ? " +
                    "where tenant_id = ? and principal_id = ? and role_id = ? and by_hand = ?",
            ).params(listOf(true, tenant(), vendor.uuid(principalId), vendor.uuid(roleId), false))
            .update() > 0
}
