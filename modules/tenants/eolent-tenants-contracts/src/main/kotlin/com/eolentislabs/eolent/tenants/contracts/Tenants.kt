package com.eolentislabs.eolent.tenants.contracts

import java.util.UUID

/** What another module may know about a tenant. */
public data class TenantSummary(
    val id: UUID,
    val slug: String,
    val name: String,
    val suspended: Boolean,
)

/** Looks tenants up for other modules (for example to show a tenant's name). Calls block; they run on virtual threads. */
public interface TenantLookup {
    public fun get(id: UUID): TenantSummary?

    /** At most [MAX_ITEMS] ids; the tenants found, in no particular order. */
    public fun getMany(ids: Collection<UUID>): List<TenantSummary>

    public companion object {
        public const val MAX_ITEMS: Int = 200
    }
}

/**
 * The first administrator named when a tenant was created, waiting for the identity module, which invites the address
 * and then completes the handover.
 */
public interface TenantAdministratorHandover {
    /** The waiting address of [tenantId], or null when there is none or it has expired. */
    public fun find(tenantId: UUID): String?

    /** Forgets the address of [tenantId]; does nothing when there is none. */
    public fun complete(tenantId: UUID)
}

/** The events the tenants module publishes. */
public object TenantEvents {
    public const val CREATED: String = "tenants.tenant.created"
    public const val UPDATED: String = "tenants.tenant.updated"
    public const val SUSPENDED: String = "tenants.tenant.suspended"
    public const val REACTIVATED: String = "tenants.tenant.reactivated"
}

/** The data of [TenantEvents.CREATED]. */
public data class TenantCreatedData(
    val tenantId: UUID,
    val slug: String,
    val name: String,
    val hasAdministrator: Boolean,
)

/** The data of [TenantEvents.UPDATED]. */
public data class TenantUpdatedData(
    val tenantId: UUID,
    val slug: String,
    val name: String,
)

/** The data of [TenantEvents.SUSPENDED] and [TenantEvents.REACTIVATED]. */
public data class TenantStatusData(
    val tenantId: UUID,
)
