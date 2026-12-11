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

/** Whether somebody holds a tenant's administrator role (hub spec/permissions.md, section 2). */
public enum class TenantAdministratorState(
    public val apiName: String,
) {
    /** At least one active user holds it. */
    ACTIVE("active"),

    /** No active user holds it, and an invited one does. */
    INVITED("invited"),

    /** Nobody who is active or invited holds it: a host operator has to invite one. */
    NONE("none"),
}

/**
 * What the host operations that read tenants report about their administrators, answered by the module that holds the
 * roles. It reads across tenants, so only a host operation may ask it, and it returns no principal. A host without such a
 * module has none, and the tenants then say nothing about it.
 */
public fun interface TenantAdministratorReport {
    /**
     * The state of each of these tenants (at most [TenantLookup.MAX_ITEMS]) at the time of the call; every id asked
     * about is in the answer.
     */
    public fun statesOf(tenantIds: Collection<UUID>): Map<UUID, TenantAdministratorState>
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
