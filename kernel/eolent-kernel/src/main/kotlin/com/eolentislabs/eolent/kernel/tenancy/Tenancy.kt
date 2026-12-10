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

/** The deployment's tenancy mode (hub `spec/tenancy.md` section 2a, ADR 0017). */
public enum class TenancyMode {
    /** Exactly one tenant, the built-in one: no tenant resolution and no host principals. */
    SINGLE,

    /** Tenants are resolved for each request (sections 1 to 6). */
    MULTI,
}

/**
 * Deployment settings of tenancy (hub `spec/tenancy.md` sections 2 and 2a). Settings that do not fit together are
 * refused, so a misconfigured deployment does not start.
 */
public data class TenancyOptions(
    /** `<label>.<baseDomain>` selects a tenant by slug; null turns host-name resolution off. */
    val baseDomain: String? = null,
    /** Labels that never take part in resolution, for example `api` or `www`. Compared without regard to case. */
    val reservedLabels: Set<String> = emptySet(),
    /** The fixed tenant of a `multi` deployment that serves one tenant. */
    @Deprecated("Use mode = TenancyMode.SINGLE (eolent.tenancy.mode=single). The hub removes the fixed tenant.")
    val fixedTenantId: UUID? = null,
    val mode: TenancyMode = TenancyMode.MULTI,
    /** The one tenant of a `single` deployment; never the nil UUID. */
    val builtInTenantId: UUID? = null,
    /** The built-in tenant's display name. */
    val builtInTenantName: String? = null,
) {
    init {
        if (mode == TenancyMode.SINGLE) {
            require(builtInTenantId != null && builtInTenantId != UUID(0, 0)) {
                "eolent.tenancy.mode=single needs eolent.tenancy.built-in-tenant-id, a UUID other than the nil UUID."
            }
            @Suppress("DEPRECATION")
            val fixed = fixedTenantId
            val refused =
                listOfNotNull(
                    "eolent.tenancy.fixed-tenant-id".takeIf { fixed != null },
                    "eolent.tenancy.base-domain".takeIf { !baseDomain.isNullOrEmpty() },
                    "eolent.tenancy.reserved-labels".takeIf { reservedLabels.isNotEmpty() },
                )
            require(refused.isEmpty()) {
                "eolent.tenancy.mode=single has one built-in tenant and resolves none; remove ${refused.joinToString()}."
            }
        } else {
            require(builtInTenantId == null && builtInTenantName.isNullOrEmpty()) {
                "eolent.tenancy.built-in-tenant-id and built-in-tenant-name belong to eolent.tenancy.mode=single."
            }
        }
    }

    /** True in a `single` deployment. */
    public val isSingle: Boolean get() = mode == TenancyMode.SINGLE

    /**
     * The one tenant that code without a request (seeds, jobs) runs in when nothing lists tenants: the built-in tenant
     * of a `single` deployment, else the fixed tenant, else null.
     */
    @Suppress("DEPRECATION")
    public val onlyTenantId: UUID? get() = builtInTenantId ?: fixedTenantId

    /** The built-in tenant of a `single` deployment, which is always active; null in `multi`. */
    public val builtInTenant: TenantInfo?
        get() = builtInTenantId?.let { TenantInfo(it, BUILT_IN_SLUG, TenantStatus.ACTIVE, builtInTenantName) }

    public companion object {
        /** The slug of the built-in tenant. It never selects it: a `single` deployment reads no host name. */
        public const val BUILT_IN_SLUG: String = "default"
    }
}

/** The directory of a `single` deployment: exactly the built-in tenant, with no table and no tenants module. */
public class BuiltInTenantDirectory(
    options: TenancyOptions,
) : TenantDirectory {
    private val tenant = requireNotNull(options.builtInTenant) { "Only a single deployment has a built-in tenant." }

    override fun findById(id: UUID): TenantInfo? = tenant.takeIf { it.id == id }

    override fun findBySlug(slug: String): TenantInfo? = tenant.takeIf { it.slug == slug }
}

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
