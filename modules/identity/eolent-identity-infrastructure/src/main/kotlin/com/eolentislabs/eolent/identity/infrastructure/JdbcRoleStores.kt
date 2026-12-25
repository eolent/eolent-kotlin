package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.data.UniqueViolations
import com.eolentislabs.eolent.identity.application.RoleAssignmentStore
import com.eolentislabs.eolent.identity.application.RoleGrantStore
import com.eolentislabs.eolent.identity.application.RolePage
import com.eolentislabs.eolent.identity.application.RolePosition
import com.eolentislabs.eolent.identity.application.RoleStore
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** The roles of the current tenant on plain JDBC: every statement names the tenant of the scope. */
public class JdbcRoleStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : RoleStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun get(id: UUID): Role? = one("id = ?", vendor.uuid(id))

    override fun findByName(normalizedName: String): Role? = one("normalized_name = ?", normalizedName)

    override fun administrator(): Role? = one("is_administrator = ?", true)

    override fun list(
        limit: Int,
        after: RolePosition?,
        ascending: Boolean,
    ): RolePage {
        val sign = if (ascending) ">" else "<"
        val direction = if (ascending) "" else " desc"
        val keyset = if (after == null) "" else " and (created_at $sign ? or (created_at = ? and id $sign ?))"
        val values =
            listOf(tenant()) +
                (after?.let { listOf(vendor.instant(it.createdAt), vendor.instant(it.createdAt), vendor.uuid(it.id)) } ?: emptyList()) +
                (limit + 1)
        val rows =
            jdbc
                .sql("$SELECT where tenant_id = ?$keyset order by created_at$direction, id$direction limit ?")
                .params(values)
                .query(::role)
                .list()
        return RolePage(rows.take(limit), rows.size > limit)
    }

    override fun count(): Int =
        jdbc
            .sql("select count(*) from eolent_identity_role where tenant_id = ?")
            .params(listOf(tenant()))
            .query(Int::class.java)
            .single()

    override fun add(role: Role) {
        jdbc
            .sql(
                "insert into eolent_identity_role (id, tenant_id, name, normalized_name, description, is_administrator, created_at, " +
                    "updated_at, version) values (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(role.id),
                    vendor.uuid(role.tenantId),
                    role.name,
                    role.normalizedName,
                    role.description,
                    role.isAdministrator,
                    vendor.instant(role.createdAt),
                    vendor.instant(role.updatedAt),
                    role.version,
                ),
            ).update()
    }

    override fun update(
        role: Role,
        expectedVersion: String,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_role set name = ?, normalized_name = ?, description = ?, updated_at = ?, version = ? " +
                    "where tenant_id = ? and id = ? and version = ?",
            ).params(
                listOf(
                    role.name,
                    role.normalizedName,
                    role.description,
                    vendor.instant(role.updatedAt),
                    role.version,
                    tenant(),
                    vendor.uuid(role.id),
                    expectedVersion,
                ),
            ).update() == 1

    override fun remove(id: UUID) {
        jdbc.sql("delete from eolent_identity_role where tenant_id = ? and id = ?").params(listOf(tenant(), vendor.uuid(id))).update()
    }

    private fun one(
        condition: String,
        value: Any?,
    ): Role? =
        jdbc
            .sql("$SELECT where tenant_id = ? and $condition")
            .params(listOf(tenant(), value))
            .query(::role)
            .optional()
            .orElse(null)

    private fun role(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Role =
        Role(
            checkNotNull(vendor.uuid(rs, "id")),
            checkNotNull(vendor.uuid(rs, "tenant_id")),
            rs.getString("name"),
            rs.getString("description"),
            rs.getBoolean("is_administrator"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT =
            "select id, tenant_id, name, description, is_administrator, created_at, updated_at, version from eolent_identity_role"
    }
}

/** The grants of the roles of the current tenant on plain JDBC. */
public class JdbcRoleGrantStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : RoleGrantStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun permissionsOf(roleIds: Collection<UUID>): Map<UUID, List<String>> {
        if (roleIds.isEmpty()) return emptyMap()
        val marks = roleIds.joinToString(", ") { "?" }
        return jdbc
            .sql("select role_id, permission from eolent_identity_role_grant where tenant_id = ? and role_id in ($marks)")
            .params(listOf(tenant()) + roleIds.map(vendor::uuid))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "role_id")) to rs.getString("permission") }
            .list()
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, permissions) -> permissions.sorted() }
    }

    override fun add(
        roleId: UUID,
        permission: String,
        at: Instant,
    ) {
        try {
            jdbc
                .sql("insert into eolent_identity_role_grant (role_id, tenant_id, permission, created_at) values (?, ?, ?, ?)")
                .params(listOf(vendor.uuid(roleId), tenant(), permission, vendor.instant(at)))
                .update()
        } catch (failure: DataIntegrityViolationException) {
            // The grant exists: another change of the role's grants came first. The change is repeated from a fresh read.
            if (UniqueViolations.read(failure) == null) throw failure
            throw ConcurrencyConflictException()
        }
    }

    override fun remove(
        roleId: UUID,
        permission: String,
    ): Boolean =
        jdbc
            .sql("delete from eolent_identity_role_grant where tenant_id = ? and role_id = ? and permission = ?")
            .params(listOf(tenant(), vendor.uuid(roleId), permission))
            .update() > 0

    override fun removeAll(roleId: UUID) {
        jdbc
            .sql(
                "delete from eolent_identity_role_grant where tenant_id = ? and role_id = ?",
            ).params(listOf(tenant(), vendor.uuid(roleId)))
            .update()
    }
}

/** Who holds which role, on plain JDBC; the checks of every request name the tenant themselves. */
public class JdbcRoleAssignmentStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : RoleAssignmentStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun countOf(roleId: UUID): Int =
        jdbc
            .sql("select count(*) from eolent_identity_role_assignment where tenant_id = ? and role_id = ?")
            .params(listOf(tenant(), vendor.uuid(roleId)))
            .query(Int::class.java)
            .single()

    override fun countHolders(
        roleId: UUID,
        statuses: Set<PrincipalStatus>,
    ): Int {
        if (statuses.isEmpty()) return 0
        val marks = statuses.joinToString(", ") { "?" }
        return jdbc
            .sql(
                "select count(*) from eolent_identity_role_assignment a join eolent_identity_principal p " +
                    "on p.id = a.principal_id and p.tenant_id = a.tenant_id " +
                    "where a.tenant_id = ? and a.role_id = ? and p.status in ($marks)",
            ).params(listOf(tenant(), vendor.uuid(roleId)) + statuses.map { it.apiName })
            .query(Int::class.java)
            .single()
    }

    override fun holderIds(
        roleId: UUID,
        statuses: Set<PrincipalStatus>,
        limit: Int,
    ): List<UUID> {
        if (statuses.isEmpty()) return emptyList()
        val marks = statuses.joinToString(", ") { "?" }
        return jdbc
            .sql(
                "select a.principal_id from eolent_identity_role_assignment a join eolent_identity_principal p " +
                    "on p.id = a.principal_id and p.tenant_id = a.tenant_id " +
                    "where a.tenant_id = ? and a.role_id = ? and p.kind = 'user' and p.status in ($marks) " +
                    "order by a.principal_id limit ?",
            ).params(listOf(tenant(), vendor.uuid(roleId)) + statuses.map { it.apiName } + limit)
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "principal_id")) }
            .list()
    }

    override fun roleIdsOf(principalIds: Collection<UUID>): Map<UUID, List<UUID>> {
        if (principalIds.isEmpty()) return emptyMap()
        val marks = principalIds.joinToString(", ") { "?" }
        return jdbc
            .sql("select principal_id, role_id from eolent_identity_role_assignment where tenant_id = ? and principal_id in ($marks)")
            .params(listOf(tenant()) + principalIds.map(vendor::uuid))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "principal_id")) to checkNotNull(vendor.uuid(rs, "role_id")) }
            .list()
            .groupBy({ it.first }, { it.second })
            .mapValues { (_, roles) -> roles.sorted() }
    }

    override fun add(
        principalId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean {
        if (roleId in roleIdsOf(listOf(principalId))[principalId].orEmpty()) return false
        try {
            jdbc
                .sql("insert into eolent_identity_role_assignment (principal_id, role_id, tenant_id, created_at) values (?, ?, ?, ?)")
                .params(listOf(vendor.uuid(principalId), vendor.uuid(roleId), tenant(), vendor.instant(at)))
                .update()
        } catch (failure: DataIntegrityViolationException) {
            // Another change gave the role first: the change is repeated from a fresh read.
            if (UniqueViolations.read(failure) == null) throw failure
            throw ConcurrencyConflictException()
        }
        return true
    }

    override fun remove(
        principalId: UUID,
        roleId: UUID,
    ): Boolean =
        jdbc
            .sql("delete from eolent_identity_role_assignment where tenant_id = ? and principal_id = ? and role_id = ?")
            .params(listOf(tenant(), vendor.uuid(principalId), vendor.uuid(roleId)))
            .update() > 0

    // A disabled user holds nothing. A principal with no user row (an agent) is not disabled: its grants count, and the
    // kernel bounds an agent by the user it acts for.
    override fun permissionsOf(
        tenantId: UUID,
        principalId: UUID,
    ): Set<String> =
        jdbc
            .sql(
                "select distinct g.permission from eolent_identity_role_assignment a " +
                    "join eolent_identity_role_grant g on g.role_id = a.role_id and g.tenant_id = a.tenant_id " +
                    "where a.tenant_id = ? and a.principal_id = ? and $NOT_DISABLED",
            ).params(listOf(vendor.uuid(tenantId), vendor.uuid(principalId), PrincipalStatus.DISABLED.apiName))
            .query { rs, _ -> rs.getString(1) }
            .list()
            .toSet()

    override fun isAdministrator(
        tenantId: UUID,
        principalId: UUID,
    ): Boolean =
        jdbc
            .sql(
                "select count(*) from eolent_identity_role_assignment a join eolent_identity_role r " +
                    "on r.id = a.role_id and r.tenant_id = a.tenant_id " +
                    "where a.tenant_id = ? and a.principal_id = ? and r.is_administrator = ? and $NOT_DISABLED",
            ).params(listOf(vendor.uuid(tenantId), vendor.uuid(principalId), true, PrincipalStatus.DISABLED.apiName))
            .query(Int::class.java)
            .single() > 0

    override fun isActiveUser(
        tenantId: UUID,
        principalId: UUID,
    ): Boolean =
        jdbc
            .sql("select count(*) from eolent_identity_principal where tenant_id = ? and id = ? and kind = ? and status = ?")
            .params(listOf(vendor.uuid(tenantId), vendor.uuid(principalId), Principal.KIND_USER, PrincipalStatus.ACTIVE.apiName))
            .query(Int::class.java)
            .single() > 0

    private companion object {
        const val NOT_DISABLED =
            "not exists (select 1 from eolent_identity_principal p where p.tenant_id = a.tenant_id and p.id = a.principal_id and p.status = ?)"
    }
}
