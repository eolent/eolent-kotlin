package com.eolentislabs.eolent.data

import jakarta.persistence.Column
import jakarta.persistence.MappedSuperclass
import org.hibernate.annotations.FilterDef
import org.hibernate.annotations.ParamDef
import org.hibernate.annotations.TenantId
import org.hibernate.annotations.Type
import java.util.UUID

/**
 * The base of an entity whose manifest `tenancy` is `tenantScoped` (hub `spec/tenancy.md` section 4, shared-database mode
 * of ADR 0006). Module code does nothing for isolation:
 *
 * - a new row gets the tenant of the current scope ([com.eolentislabs.eolent.kernel.tenancy.TenantContext]) and keeps it;
 *   a row created with another tenant set is refused;
 * - every statement Hibernate generates for it (reads, `em.find`, the `UPDATE` and `DELETE` of a change, JPQL bulk
 *   statements) is confined to the tenant the session was opened in, the tenant of the scope that began the transaction;
 * - with no tenant in that scope, any such statement fails with
 *   [com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException] instead of reading or writing across tenants.
 *
 * Native SQL and plain JDBC bypass all of this: they add the tenant condition themselves.
 *
 * An entity class and its members must be open for Hibernate's lazy proxies: declare them `open`, or configure the Kotlin
 * `jpa` and `all-open` compiler plugins in the application's build so they open the classes annotated `@Entity` and
 * `@MappedSuperclass` (docs/getting-started.md shows the build).
 *
 * The table has a `tenant_id` column that is not null: `uuid` on PostgreSQL, `binary(16)` on MySQL.
 *
 * Hibernate confines `@TenantId` entities with a filter named `_tenantId` and reuses a definition of that name when one
 * exists: the one declared here gives its parameter the type that refuses "no tenant" ([TenantIdType]).
 */
@FilterDef(
    name = TenantColumn.FILTER,
    defaultCondition = "",
    autoEnabled = false,
    applyToLoadByKey = true,
    parameters = [ParamDef(name = TenantColumn.PARAMETER, type = TenantIdType::class)],
)
@MappedSuperclass
public abstract class TenantScopedEntity {
    /**
     * The tenant of the row; Hibernate sets it when the row is inserted. Open, as every member of an entity is, so Hibernate
     * can make lazy proxies of the entity (a final getter stops it: HHH000305 at startup).
     */
    @field:TenantId
    @field:Type(TenantIdType::class)
    @field:Column(name = "tenant_id", nullable = false, updatable = false)
    public open var tenantId: UUID? = null
        protected set
}
