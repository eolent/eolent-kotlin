package com.eolentislabs.eolent.tenants.application

import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.domain.PendingAdministrator
import com.eolentislabs.eolent.tenants.domain.ReleasedSlug
import com.eolentislabs.eolent.tenants.domain.Tenant
import java.time.Instant
import java.util.UUID

/** Where a page of the list starts: after the tenant created at [createdAt] with [id] (newest first). */
public data class TenantPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of the list, and whether more follow. */
public data class TenantPage(
    val items: List<Tenant>,
    val hasMore: Boolean,
)

/**
 * The tenants' tables. Writes join the transaction of the unit of work they run in. Calls block; they run on virtual
 * threads.
 */
public interface TenantStore {
    public fun get(id: UUID): Tenant?

    public fun getMany(ids: Collection<UUID>): List<Tenant>

    /** [slug] compares exactly. */
    public fun findBySlug(slug: String): Tenant?

    /** Newest first; [status] null is every status; [text] matches slug or name, ignoring case. */
    public fun list(
        limit: Int,
        after: TenantPosition?,
        status: TenantStatus?,
        text: String?,
    ): TenantPage

    public fun count(
        status: TenantStatus?,
        text: String?,
    ): Int

    /** Adds a tenant; a slug another tenant has is a unique violation of [SLUG_CONSTRAINT]. */
    public fun add(tenant: Tenant)

    /**
     * Saves the changed [tenant] if its row still has [expectedVersion]; false when another change came first (or the
     * tenant was removed).
     */
    public fun update(
        tenant: Tenant,
        expectedVersion: String,
    ): Boolean

    public companion object {
        /** The unique constraint of the tenants' slugs. */
        public const val SLUG_CONSTRAINT: String = "uq_eolent_tenant_slug"
    }
}

/** The slugs that renames gave up, each held for a cooldown. Writes join the active transaction. */
public interface ReleasedSlugStore {
    public fun get(slug: String): ReleasedSlug?

    /** Records [released], replacing an earlier record of its slug. */
    public fun save(released: ReleasedSlug)

    public fun remove(slug: String)
}

/** The addresses of new tenants' first administrators, until the identity module takes them. */
public interface PendingAdministratorStore {
    public fun get(tenantId: UUID): PendingAdministrator?

    public fun add(pending: PendingAdministrator)

    public fun remove(tenantId: UUID)

    /** Removes the addresses that waited since before [before]. */
    public fun removeExpired(before: Instant)
}

/** Labels that are never a tenant's slug: the deployment's reserved labels (`api`, `www`, ...). */
public fun interface ReservedSlugs {
    public fun isReserved(slug: String): Boolean
}

/** Forgets what a cache knows about a tenant, after a change of it committed. */
public fun interface TenantCacheInvalidator {
    public fun invalidate(
        tenantId: UUID,
        slugs: Collection<String>,
    )

    public companion object {
        public val NONE: TenantCacheInvalidator = TenantCacheInvalidator { _, _ -> }
    }
}
