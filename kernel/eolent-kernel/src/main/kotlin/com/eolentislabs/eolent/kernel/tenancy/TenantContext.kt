package com.eolentislabs.eolent.kernel.tenancy

import com.eolentislabs.eolent.kernel.security.Caller
import java.util.UUID

/**
 * The tenant and the caller of the current scope.
 *
 * Both are carried by [ScopedValue]s: they are visible to the code called inside [run] and to the
 * children of a structured task scope, and to nothing else. They do not cross into a plain executor thread, so code
 * that hands work to another thread (the outbox dispatcher, audit writing, jobs) binds them again there.
 */
public object TenantContext {
    private val TENANT: ScopedValue<UUID> = ScopedValue.newInstance()
    private val CALLER: ScopedValue<Caller> = ScopedValue.newInstance()

    /** The tenant of this scope, or null when there is none (host principal, `none` operation, background code). */
    public val currentTenantId: UUID? get() = if (TENANT.isBound) TENANT.get() else null

    /** The authenticated caller of this scope, or null for an unauthenticated call or system work. */
    public val currentCaller: Caller? get() = if (CALLER.isBound) CALLER.get() else null

    /** The tenant of this scope; throws [TenantRequiredException] when there is none. */
    public fun requireTenantId(): UUID = currentTenantId ?: throw TenantRequiredException()

    /**
     * Runs [block] with [tenantId] (null: no tenant) and [caller] (null: none) as this scope's context.
     *
     * This is the entry point that binds a request's context: the web layer calls it with the tenant that
     * [TenantResolver] resolved, so a host principal is in a tenant only after the resolver checked its permission
     * to switch. A user or agent is refused any tenant but its own.
     */
    public fun <T> run(
        tenantId: UUID?,
        caller: Caller?,
        block: () -> T,
    ): T {
        // A ScopedValue cannot be unbound inside a binding: asking for "no tenant" (or "no caller") inside a scope that
        // has one would silently keep the outer value. Refuse that instead of leaking it into the block.
        check(tenantId != null || !TENANT.isBound) { "Cannot clear the tenant inside a scope that has one; start the work outside it." }
        check(caller != null || !CALLER.isBound) { "Cannot clear the caller inside a scope that has one; start the work outside it." }
        // Only a host principal acts in a tenant other than its own (by switching); a user or agent never does. A user or
        // agent may act with no tenant: a `none` operation uses none (spec/tenancy.md section 3), and tenant-scoped data
        // then fails closed.
        check(caller == null || caller.isHost || tenantId == null || caller.tenantId == tenantId) {
            "A user or agent can act only in its own tenant; only a host principal switches tenants."
        }
        var carrier: ScopedValue.Carrier? = null
        if (tenantId != null) carrier = ScopedValue.where(TENANT, tenantId)
        if (caller != null) carrier = carrier?.where(CALLER, caller) ?: ScopedValue.where(CALLER, caller)
        // Not `carrier?.call(...) ?: block()`: a block that returns null would then run twice.
        if (carrier == null) return block()
        return carrier.call<T, RuntimeException> { block() }
    }

    /**
     * Runs system work (no caller) in [tenantId]: background jobs, event handlers and migrations set the tenant
     * explicitly this way (hub `spec/tenancy.md` section 4, fail closed). It refuses to run inside a caller's scope,
     * so request code cannot use it to switch tenants without the permission check of [TenantResolver].
     */
    public fun <T> inTenant(
        tenantId: UUID,
        block: () -> T,
    ): T {
        check(!CALLER.isBound) { "inTenant is for system work; a caller's tenant is set where the request is resolved." }
        return run(tenantId, null, block)
    }
}
