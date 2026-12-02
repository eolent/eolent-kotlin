package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import org.hibernate.context.spi.CurrentTenantIdentifierResolver
import org.hibernate.type.SqlTypes
import org.hibernate.type.descriptor.WrapperOptions
import org.hibernate.usertype.UserType
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.UUID

/**
 * How the `tenant_id` of a [TenantScopedEntity] fails closed.
 *
 * Hibernate confines the statements of an entity with `@TenantId` by binding the current tenant, and writes the condition
 * as `tenant_id = coalesce(?, tenant_id)`: a null tenant would match every row. So Hibernate never sees a null: with no
 * tenant in the scope, the resolver hands it [NO_TENANT], and the tenant's type ([TenantIdType]) refuses to bind that
 * value, so the statement fails with [TenantRequiredException] before it reaches the database (hub `spec/tenancy.md`
 * section 4: access to tenant-scoped data with no tenant context is an error, never a query across tenants).
 */
internal object TenantColumn {
    /** What Hibernate is given when the scope has no tenant; never bound to a statement. */
    val NO_TENANT: UUID = UUID(0, 0)

    /** The name of the filter Hibernate confines `@TenantId` entities with, and of its parameter (Hibernate 7). */
    const val FILTER = "_tenantId"
    const val PARAMETER = "tenantId"
}

/** The current tenant for Hibernate: the tenant of [TenantContext], or the "no tenant" value that is never bound. */
public class EolentTenantIdentifierResolver : CurrentTenantIdentifierResolver<UUID> {
    override fun resolveCurrentTenantIdentifier(): UUID = TenantContext.currentTenantId ?: TenantColumn.NO_TENANT

    override fun validateExistingCurrentSessions(): Boolean = true

    // No tenant sees the rows of every tenant (hub spec/tenancy.md section 4: no cross-tenant exception in 0.1).
    override fun isRoot(tenantId: UUID): Boolean = false
}

/**
 * The type of the tenant, in the column and in the filter Hibernate confines statements with: the database's UUID type
 * (`uuid` on PostgreSQL, `binary(16)` on MySQL), except that binding the "no tenant" value throws
 * [TenantRequiredException]. Used by [TenantScopedEntity]; module code does not name it.
 */
public class TenantIdType : UserType<UUID> {
    override fun getSqlType(): Int = SqlTypes.UUID

    override fun returnedClass(): Class<UUID> = UUID::class.java

    override fun nullSafeGet(
        rs: ResultSet,
        position: Int,
        options: WrapperOptions,
    ): UUID? = uuidType(options).jdbcValueExtractor.extract(rs, position, options)

    override fun nullSafeSet(
        st: PreparedStatement,
        value: UUID?,
        position: Int,
        options: WrapperOptions,
    ) {
        if (value == TenantColumn.NO_TENANT) throw TenantRequiredException()
        uuidType(options).jdbcValueBinder.bind(st, value, position, options)
    }

    override fun deepCopy(value: UUID?): UUID? = value

    override fun isMutable(): Boolean = false

    // The dialect's own mapping of a UUID, so the column is read and written exactly as a plain UUID attribute would be.
    private fun uuidType(options: WrapperOptions) = options.typeConfiguration.basicTypeRegistry.resolve(UUID::class.java, SqlTypes.UUID)
}
