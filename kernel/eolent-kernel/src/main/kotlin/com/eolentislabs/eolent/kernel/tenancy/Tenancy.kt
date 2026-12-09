package com.eolentislabs.eolent.kernel.tenancy

import java.util.UUID

/** The `x-eolent-tenancy` of an operation (hub `spec/api-conventions.md`, `spec/tenancy.md` section 3). */
public enum class Tenancy {
    /** Requires a resolved, active tenant. */
    TENANT_SCOPED,

    /** Uses no tenant; resolution still runs and its errors still apply. */
    NONE,
}

/** `active` or `suspended` (hub `spec/tenancy.md` section 1). */
public enum class TenantStatus { ACTIVE, SUSPENDED }

/** What the kernel needs to know about a tenant. */
public data class TenantInfo(
    val id: UUID,
    val slug: String,
    val status: TenantStatus,
    val name: String? = null,
)

/** Looks tenants up. The tenants module provides it; tests use an in-memory one. Blocking: calls run on virtual threads. */
public interface TenantDirectory {
    public fun findById(id: UUID): TenantInfo?

    /** [slug] is already lowercase. */
    public fun findBySlug(slug: String): TenantInfo?
}

/** Deployment settings of tenant resolution (hub `spec/tenancy.md` section 2). */
public data class TenancyOptions(
    /** `<label>.<baseDomain>` selects a tenant by slug; null turns host-name resolution off. */
    val baseDomain: String? = null,
    /** Labels that never take part in resolution, for example `api` or `www`. Compared without regard to case. */
    val reservedLabels: Set<String> = emptySet(),
    /** The fixed tenant of a single-tenant deployment (step 4). */
    val fixedTenantId: UUID? = null,
)

/** Lists the tenants whose status is `active`: the targets of `perTenant` jobs. The tenants module provides it. */
public fun interface ActiveTenantList {
    public fun listActive(): List<UUID>
}

/**
 * The bound tenant of a module (hub `spec/tenancy.md` section 4, ADR 0017): the one tenant its `boundTenant` jobs run in,
 * or null when the deployment binds none.
 */
public fun interface BoundTenantProvider {
    public fun boundTenant(module: String): UUID?
}
