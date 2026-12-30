package com.eolentislabs.eolent.identity.infrastructure

import com.eolentislabs.eolent.data.SqlVendor
import com.eolentislabs.eolent.identity.application.DepartmentMemberStore
import com.eolentislabs.eolent.identity.application.DepartmentPage
import com.eolentislabs.eolent.identity.application.DepartmentPosition
import com.eolentislabs.eolent.identity.application.DepartmentStore
import com.eolentislabs.eolent.identity.domain.Department
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.springframework.jdbc.core.simple.JdbcClient
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** The departments of the current tenant on plain JDBC: every statement names the tenant of the scope. */
public class JdbcDepartmentStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : DepartmentStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun get(id: UUID): Department? = one("id = ?", vendor.uuid(id))

    override fun findByName(normalizedName: String): Department? = one("normalized_name = ?", normalizedName)

    override fun list(
        limit: Int,
        after: DepartmentPosition?,
        ascending: Boolean,
    ): DepartmentPage {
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
                .query(::department)
                .list()
        return DepartmentPage(rows.take(limit), rows.size > limit)
    }

    override fun count(): Int =
        jdbc
            .sql("select count(*) from eolent_identity_department where tenant_id = ?")
            .params(listOf(tenant()))
            .query(Int::class.java)
            .single()

    override fun findActiveByNames(
        normalizedNames: List<String>,
        among: Set<UUID>?,
    ): List<Department> {
        if (normalizedNames.isEmpty() || among?.isEmpty() == true) return emptyList()
        val ids = among.orEmpty().map(vendor::uuid)
        val restriction = if (among == null) "" else " and id in (${marks(ids.size)})"
        return jdbc
            .sql("$SELECT where tenant_id = ? and is_active = ? and normalized_name in (${marks(normalizedNames.size)})$restriction")
            .params(listOf(tenant(), true) + normalizedNames + ids)
            .query(::department)
            .list()
    }

    private fun marks(count: Int): String = List(count) { "?" }.joinToString()

    override fun add(department: Department) {
        jdbc
            .sql(
                "insert into eolent_identity_department (id, tenant_id, name, normalized_name, is_active, created_at, updated_at, " +
                    "version) values (?, ?, ?, ?, ?, ?, ?, ?)",
            ).params(
                listOf(
                    vendor.uuid(department.id),
                    vendor.uuid(department.tenantId),
                    department.name,
                    department.normalizedName,
                    department.isActive,
                    vendor.instant(department.createdAt),
                    vendor.instant(department.updatedAt),
                    department.version,
                ),
            ).update()
    }

    override fun update(
        department: Department,
        expectedVersion: String,
    ): Boolean =
        jdbc
            .sql(
                "update eolent_identity_department set name = ?, normalized_name = ?, is_active = ?, updated_at = ?, version = ? " +
                    "where tenant_id = ? and id = ? and version = ?",
            ).params(
                listOf(
                    department.name,
                    department.normalizedName,
                    department.isActive,
                    vendor.instant(department.updatedAt),
                    department.version,
                    tenant(),
                    vendor.uuid(department.id),
                    expectedVersion,
                ),
            ).update() == 1

    private fun one(
        condition: String,
        value: Any?,
    ): Department? =
        jdbc
            .sql("$SELECT where tenant_id = ? and $condition")
            .params(listOf(tenant(), value))
            .query(::department)
            .optional()
            .orElse(null)

    private fun department(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Department =
        Department(
            checkNotNull(vendor.uuid(rs, "id")),
            checkNotNull(vendor.uuid(rs, "tenant_id")),
            rs.getString("name"),
            rs.getBoolean("is_active"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT = "select id, tenant_id, name, is_active, created_at, updated_at, version from eolent_identity_department"
    }
}

/** Who belongs to the departments of the current tenant, on plain JDBC. */
public class JdbcDepartmentMemberStore(
    private val jdbc: JdbcClient,
    private val vendor: SqlVendor,
) : DepartmentMemberStore {
    private fun tenant(): Any? = vendor.uuid(TenantContext.requireTenantId())

    override fun memberIds(departmentId: UUID): List<UUID> =
        jdbc
            .sql(
                "select principal_id from eolent_identity_department_member where tenant_id = ? and department_id = ? " +
                    "order by created_at, principal_id",
            ).params(listOf(tenant(), vendor.uuid(departmentId)))
            .query { rs, _ -> checkNotNull(vendor.uuid(rs, "principal_id")) }
            .list()

    override fun addMember(
        departmentId: UUID,
        userId: UUID,
        at: Instant,
    ): Boolean {
        val exists =
            jdbc
                .sql(
                    "select count(*) from eolent_identity_department_member where tenant_id = ? and department_id = ? and principal_id = ?",
                ).params(listOf(tenant(), vendor.uuid(departmentId), vendor.uuid(userId)))
                .query(Int::class.java)
                .single() > 0
        if (exists) return false
        // A concurrent request that made the membership first is a unique violation, which the unit of work types.
        jdbc
            .sql(
                "insert into eolent_identity_department_member (department_id, principal_id, tenant_id, created_at) " +
                    "values (?, ?, ?, ?)",
            ).params(listOf(vendor.uuid(departmentId), vendor.uuid(userId), tenant(), vendor.instant(at)))
            .update()
        return true
    }

    override fun removeMember(
        departmentId: UUID,
        userId: UUID,
    ): Boolean =
        jdbc
            .sql("delete from eolent_identity_department_member where tenant_id = ? and department_id = ? and principal_id = ?")
            .params(listOf(tenant(), vendor.uuid(departmentId), vendor.uuid(userId)))
            .update() > 0

    override fun activeDepartmentsOf(userId: UUID): List<Department> =
        jdbc
            .sql(
                "$SELECT where tenant_id = ? and is_active = ? and id in (select department_id from eolent_identity_department_member " +
                    "where tenant_id = ? and principal_id = ?) order by created_at, id",
            ).params(listOf(tenant(), true, tenant(), vendor.uuid(userId)))
            .query(::department)
            .list()

    private fun department(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") row: Int,
    ): Department =
        Department(
            checkNotNull(vendor.uuid(rs, "id")),
            checkNotNull(vendor.uuid(rs, "tenant_id")),
            rs.getString("name"),
            rs.getBoolean("is_active"),
            checkNotNull(vendor.instant(rs, "created_at")),
            checkNotNull(vendor.instant(rs, "updated_at")),
            rs.getString("version"),
        )

    private companion object {
        const val SELECT = "select id, tenant_id, name, is_active, created_at, updated_at, version from eolent_identity_department"
    }
}
