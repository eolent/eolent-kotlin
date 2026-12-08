package com.eolentislabs.eolent.tenants.application

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.tenancy.ActiveTenants
import com.eolentislabs.eolent.kernel.tenancy.TenantSeeds
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorHandover
import com.eolentislabs.eolent.tenants.contracts.TenantEvents
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import com.eolentislabs.eolent.tenants.contracts.TenantSummary
import com.eolentislabs.eolent.tenants.domain.Tenant
import java.time.Clock
import java.util.UUID

/**
 * The reads of the tenants module, and what it offers other modules ([TenantLookup], [TenantAdministratorHandover]).
 * Everything here goes to the stores directly, so another module calls it inside its own unit of work: [complete] then
 * commits with that unit of work's changes.
 */
public class TenantQueries(
    private val stores: TenantStores,
    private val clock: Clock,
    private val options: TenantsOptions = TenantsOptions(),
) : TenantLookup,
    TenantAdministratorHandover,
    ActiveTenants {
    /** One tenant; `404` when there is none. */
    public fun getRequired(id: UUID): Tenant = stores.tenants.get(id) ?: throw NotFoundException()

    /** A page of the list, newest first. */
    public fun list(
        limit: Int,
        after: TenantPosition?,
        status: TenantStatus?,
        text: String?,
    ): TenantPage = stores.tenants.list(limit, after, status, text)

    /** How many tenants match [status] (all when null) and [text]. */
    public fun count(
        status: TenantStatus?,
        text: String?,
    ): Int = stores.tenants.count(status, text)

    /** Every active tenant, a page at a time (the kernel's tenant seeds run in each at startup). */
    override fun activeTenantIds(): List<UUID> {
        val ids = mutableListOf<UUID>()
        var after: TenantPosition? = null
        do {
            val page = stores.tenants.list(PAGE, after, TenantStatus.ACTIVE, null)
            ids += page.items.map { it.id }
            after = page.items.lastOrNull()?.let { TenantPosition(it.createdAt, it.id) }
        } while (page.hasMore && after != null)
        return ids
    }

    override fun get(id: UUID): TenantSummary? = stores.tenants.get(id)?.let(::summary)

    override fun getMany(ids: Collection<UUID>): List<TenantSummary> {
        require(ids.size <= TenantLookup.MAX_ITEMS) { "At most ${TenantLookup.MAX_ITEMS} ids." }
        return stores.tenants.getMany(ids).map(::summary)
    }

    override fun find(tenantId: UUID): String? =
        stores.pending
            .get(tenantId)
            ?.takeIf { it.createdAt + options.pendingAdministratorLifetime > clock.instant() }
            ?.email

    // In the caller's transaction when it has one (the identity module completes the handover in the unit of work
    // that creates the administrator), or on its own.
    override fun complete(tenantId: UUID) {
        stores.pending.remove(tenantId)
    }

    private companion object {
        const val PAGE = 200
    }

    private fun summary(tenant: Tenant) = TenantSummary(tenant.id, tenant.slug, tenant.name, tenant.status == TenantStatus.SUSPENDED)
}

/** Creates the tenants a deployment must have, at startup, when they are missing. */
public class TenantProvisioner(
    private val service: TenantService,
    private val tenants: TenantStore,
) {
    /** Creates [seed] unless a tenant with its slug (and id, when given) exists; a clash of the two is an error. */
    public fun ensure(seed: TenantSeed): UUID {
        find(seed)?.let { return it }
        val administrator = seed.administratorEmail?.takeIf { it.isNotBlank() }?.let(::AdministratorRequest)
        return try {
            service.create(CreateTenant(seed.slug, seed.name, administrator), seed.id).id
        } catch (
            @Suppress("TooGenericExceptionCaught") race: RuntimeException,
        ) {
            // Another instance created it first: read again, in a new unit of work.
            find(seed) ?: throw race
        }
    }

    private fun find(seed: TenantSeed): UUID? {
        val bySlug = tenants.findBySlug(seed.slug)
        if (bySlug != null) {
            check(seed.id == null || bySlug.id == seed.id) {
                "A tenant with the slug \"${seed.slug}\" exists with another id (${bySlug.id}) than the configured ${seed.id}."
            }
            return bySlug.id
        }
        val byId = seed.id?.let(tenants::get) ?: return null
        check(byId.slug == seed.slug) {
            "A tenant with the id ${seed.id} exists with another slug (\"${byId.slug}\") than the configured \"${seed.slug}\"."
        }
        return byId.id
    }
}

/**
 * Runs the modules' tenant seeds in each new tenant, when its creation is delivered ([TenantEvents.CREATED], also for
 * the tenants of `eolent.tenants.seed`). A seed that fails throws, so the outbox delivers the event again later; the
 * seeds are idempotent, so a repeat makes nothing twice.
 */
public class TenantSeedsOfNewTenants(
    private val seeds: TenantSeeds,
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(TenantEvents.CREATED)

    override fun handle(envelope: EventEnvelope) {
        val tenantId = UUID.fromString(checkNotNull(envelope.data.get("tenantId")?.stringValue()) { "The event names no tenant." })
        seeds.ensure(tenantId)
    }
}
