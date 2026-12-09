package com.eolentislabs.eolent.kernel.tenancy

import java.util.UUID

/**
 * The data a module's tenants start with (a lookup's starting rows): [ensure] runs with the tenant set and makes what is
 * missing. It runs again at every start of the host and for every new tenant, and an event may be delivered again, so it
 * must be idempotent: make nothing the tenant already has. It may also run at the same moment in two places (the start of
 * two instances, or a start and the new tenant's event), so its check and its writes go in one serializable unit of
 * work (`UnitOfWork.runSerializable`, which repeats the loser), or a unique violation of what it writes counts as
 * already seeded. A module registers one as a bean.
 */
public interface TenantSeed {
    public fun ensure()
}

/** The tenants that are active. The tenants module provides it; a single-tenant deployment needs none. */
public interface ActiveTenants {
    public fun activeTenantIds(): List<UUID>
}

/** Runs every [TenantSeed] in a tenant, as system work (no caller), in the order given. */
public class TenantSeeds(
    seeds: List<TenantSeed>,
) {
    private val seeds: List<TenantSeed> = seeds.toList()

    public val isEmpty: Boolean get() = seeds.isEmpty()

    /** Runs the seeds in [tenantId]; the first that fails stops the rest, and its exception is thrown. */
    public fun ensure(tenantId: UUID) {
        if (seeds.isEmpty()) return
        TenantContext.inTenant(tenantId) { seeds.forEach { it.ensure() } }
    }

    /**
     * Runs the seeds in every tenant of the deployment: the fixed tenant of a single-tenant deployment, else every tenant
     * [active] names (none without the tenants module). A tenant whose seeds fail does not stop the others: its failure
     * is answered, by tenant, and its seeds run again at the next start (or from its event). A failure to list the
     * tenants is not caught: the database is not there, and the start fails as it would anyway.
     *
     * It runs every seed in every tenant, one tenant after another, so its time grows with tenants times seeds. A tenant
     * created while the list is read may be missed by this pass; its creation event runs its seeds.
     */
    public fun ensureAll(
        fixedTenantId: UUID?,
        active: ActiveTenants?,
    ): Map<UUID, RuntimeException> {
        if (seeds.isEmpty()) return emptyMap()
        val tenants = fixedTenantId?.let(::listOf) ?: active?.activeTenantIds().orEmpty()
        val failures = linkedMapOf<UUID, RuntimeException>()
        for (tenant in tenants) {
            try {
                ensure(tenant)
            } catch (
                @Suppress("TooGenericExceptionCaught") failure: RuntimeException,
            ) {
                failures[tenant] = failure
            }
        }
        return failures
    }
}
