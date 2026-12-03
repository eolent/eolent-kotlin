package com.eolentislabs.eolent.tenants.application

import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.contracts.TenantCreatedData
import com.eolentislabs.eolent.tenants.contracts.TenantEvents
import com.eolentislabs.eolent.tenants.contracts.TenantStatusData
import com.eolentislabs.eolent.tenants.contracts.TenantUpdatedData
import com.eolentislabs.eolent.tenants.domain.PendingAdministrator
import com.eolentislabs.eolent.tenants.domain.ReleasedSlug
import com.eolentislabs.eolent.tenants.domain.Tenant
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Locale
import java.util.UUID

/** The stores of the tenants module, together. */
public class TenantStores(
    public val tenants: TenantStore,
    public val released: ReleasedSlugStore,
    public val pending: PendingAdministratorStore,
)

/**
 * The changes of the tenants module. Each validates, changes the tenant and commits through the [UnitOfWork], with the
 * event it publishes; the API layer only translates HTTP. Tenants are not tenant-scoped: these run with or without a
 * tenant. The reads are [TenantQueries].
 */
public class TenantService(
    private val stores: TenantStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val reserved: ReservedSlugs,
    private val cache: TenantCacheInvalidator,
    private val options: TenantsOptions = TenantsOptions(),
    /** Records the audit entries of the changes (host entries: a tenant belongs to no tenant); null records none. */
    private val audit: AuditTrail? = null,
) {
    /**
     * Creates a tenant, with the id [id] when given (a deployment that keeps a fixed one) or a new UUIDv7. With an
     * administrator, the address waits for the identity module
     * ([com.eolentislabs.eolent.tenants.contracts.TenantAdministratorHandover]).
     */
    public fun create(
        request: CreateTenant,
        id: UUID? = null,
    ): Tenant {
        TenantValidation.check(request)
        val slug = checkNotNull(request.slug)
        val tenant =
            committing(slug) {
                unitOfWork.run { outbox ->
                    val now = now(clock)
                    ensureSlugAvailable(slug, null, now)
                    val tenant =
                        Tenant(id ?: ids.next(), slug, checkNotNull(request.name), TenantStatus.ACTIVE, null, now, now, newVersion())
                    stores.tenants.add(tenant)
                    request.administrator?.let { administrator ->
                        stores.pending.removeExpired(now - options.pendingAdministratorLifetime)
                        stores.pending.add(PendingAdministrator(tenant.id, administrator.email.trim().lowercase(Locale.ROOT), now))
                    }
                    publish(
                        outbox,
                        TenantEvents.CREATED,
                        TenantCreatedData(
                            tenant.id,
                            tenant.slug,
                            tenant.name,
                            request.administrator != null,
                        ),
                        tenant,
                    )
                    audit(outbox, AuditKind.CREATE, tenant, null)
                    tenant
                }
            }
        cache.invalidate(tenant.id, listOf(tenant.slug))
        return tenant
    }

    /**
     * Changes the name or the slug of a tenant. [precondition] checks the loaded tenant first (the `If-Match` of the
     * request), before the change is looked at; an unchanged tenant is returned as it is and nothing is published.
     */
    public fun update(
        id: UUID,
        change: UpdateTenant,
        precondition: (Tenant) -> Unit = {},
    ): Tenant {
        var oldSlug: String? = null
        val tenant =
            committing(change.slug ?: "") {
                // A concurrent change between the read and the save is read afresh, where the precondition decides
                // (a stale If-Match is then 412, as it would have been had the change come first).
                unitOfWork.runRetryingConflicts { outbox ->
                    oldSlug = null
                    val tenant = stores.tenants.get(id) ?: throw NotFoundException()
                    precondition(tenant)
                    TenantValidation.check(change)
                    val before = shown(tenant)
                    val now = now(clock)
                    val previous = tenant.slug
                    val version = tenant.version
                    val renamed = change.name != null && change.name != tenant.name
                    val reslugged = change.slug != null && change.slug != tenant.slug
                    if (renamed) tenant.name = checkNotNull(change.name)
                    if (reslugged) {
                        val slug = checkNotNull(change.slug)
                        ensureSlugAvailable(slug, tenant.id, now)
                        // The old slug stays taken for the cooldown, so no instance still maps it to this tenant.
                        stores.released.save(ReleasedSlug(previous, tenant.id, now))
                        tenant.slug = slug
                    }
                    if (renamed || reslugged) {
                        save(tenant, version, now)
                        publish(outbox, TenantEvents.UPDATED, TenantUpdatedData(tenant.id, tenant.slug, tenant.name), tenant)
                        audit(outbox, AuditKind.UPDATE, tenant, before)
                        oldSlug = previous
                    }
                    tenant
                }
            }
        oldSlug?.let { cache.invalidate(tenant.id, listOf(it, tenant.slug)) }
        return tenant
    }

    /** Suspends a tenant. Suspending a suspended tenant changes nothing and publishes nothing. */
    public fun suspend(id: UUID): Tenant = setStatus(id, TenantStatus.SUSPENDED)

    /** Reactivates a tenant. Reactivating an active tenant changes nothing and publishes nothing. */
    public fun reactivate(id: UUID): Tenant = setStatus(id, TenantStatus.ACTIVE)

    private fun setStatus(
        id: UUID,
        status: TenantStatus,
    ): Tenant {
        var changed = false
        // No precondition: a concurrent change of the tenant is a lost race, and the next attempt reads it afresh (and
        // finds the status already set when the other change was the same).
        val tenant =
            unitOfWork.runRetryingConflicts { outbox ->
                changed = false
                val tenant = stores.tenants.get(id) ?: throw NotFoundException()
                if (tenant.status != status) {
                    val before = shown(tenant)
                    val now = now(clock)
                    val version = tenant.version
                    tenant.status = status
                    tenant.suspendedAt = if (status == TenantStatus.SUSPENDED) now else null
                    save(tenant, version, now)
                    val event = if (status == TenantStatus.SUSPENDED) TenantEvents.SUSPENDED else TenantEvents.REACTIVATED
                    publish(outbox, event, TenantStatusData(tenant.id), tenant)
                    audit(outbox, AuditKind.UPDATE, tenant, before)
                    changed = true
                }
                tenant
            }
        if (changed) cache.invalidate(tenant.id, listOf(tenant.slug))
        return tenant
    }

    private fun save(
        tenant: Tenant,
        expectedVersion: String,
        now: Instant,
    ) {
        tenant.updatedAt = now
        tenant.version = newVersion()
        if (!stores.tenants.update(tenant, expectedVersion)) throw ConcurrencyConflictException()
    }

    // The audit entry of a change, with the change set of the tenant as the API shows it, less its version and updatedAt
    // (they change with every change and are noise in the log). suspendedAt stays: it is the tenant's own data, set by a
    // suspension and cleared by a reactivation, and the log should say when a tenant was suspended.
    private fun audit(
        outbox: Outbox,
        kind: AuditKind,
        tenant: Tenant,
        before: ObjectNode?,
    ) {
        audit?.recordChange(outbox, MODULE, ENTITY, kind, tenant.id.toString(), AuditChanges.between(before, shown(tenant)))
    }

    private fun shown(tenant: Tenant): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", tenant.id.toString())
            .put("slug", tenant.slug)
            .put("name", tenant.name)
            .put("status", statusName(tenant.status))
            .put("suspendedAt", tenant.suspendedAt?.toString())
            .put("createdAt", tenant.createdAt.toString())

    private fun publish(
        outbox: Outbox,
        type: String,
        data: Any,
        tenant: Tenant,
    ) {
        outbox.publish(type, data, tenant.id.toString())
    }

    // The slug rules that need data: a reserved label, another tenant that has it, a slug another tenant gave up less
    // than the cooldown ago. A tenant may take back a slug it gave up; a stale record goes away with this change.
    private fun ensureSlugAvailable(
        slug: String,
        self: UUID?,
        now: Instant,
    ) {
        if (reserved.isReserved(slug)) throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/slug"))
        val holder = stores.tenants.findBySlug(slug)?.id
        val released = stores.released.get(slug)
        val held = released != null && released.tenantId != self && released.releasedAt + options.effectiveSlugReuseCooldown > now
        if ((holder != null && holder != self) || held) throw taken(slug)
        if (released != null) stores.released.remove(slug)
    }

    // Two requests raced past the check: the unique index of the slug decided.
    private fun <T> committing(
        slug: String,
        work: () -> T,
    ): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == TenantStore.SLUG_CONSTRAINT) throw taken(slug)
            throw violation
        }

    public companion object {
        private const val MODULE = "tenants"
        private const val ENTITY = "Tenant"

        /** A slug that another tenant has, or gave up less than the cooldown ago. */
        public val SLUG_TAKEN: ErrorType = ErrorType(ErrorCode.module("Tenants", "Tenants", "SlugTaken"), 409)

        private fun taken(slug: String) = ModuleException(SLUG_TAKEN, "The slug is taken.", mapOf("slug" to slug))

        // Microseconds: what both databases keep.
        private fun now(clock: Clock): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

        private fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")

        /** The status a filter value names (`active` or `suspended`), or null for another value. */
        public fun parseStatus(text: String?): TenantStatus? =
            when (text?.lowercase(Locale.ROOT)) {
                "active" -> TenantStatus.ACTIVE
                "suspended" -> TenantStatus.SUSPENDED
                else -> null
            }

        /** The name of a status as the API shows it. */
        public fun statusName(status: TenantStatus): String = if (status == TenantStatus.SUSPENDED) "suspended" else "active"
    }
}
