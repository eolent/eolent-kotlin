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

    /** Runs [block] with [tenantId] (null: no tenant) and [caller] (null: none) as this scope's context. */
    public fun <T> run(
        tenantId: UUID?,
        caller: Caller?,
        block: () -> T,
    ): T {
        // A ScopedValue cannot be unbound inside a binding: asking for "no tenant" (or "no caller") inside a scope that
        // has one would silently keep the outer value. Refuse that instead of leaking it into the block.
        check(tenantId != null || !TENANT.isBound) { "Cannot clear the tenant inside a scope that has one; start the work outside it." }
        check(caller != null || !CALLER.isBound) { "Cannot clear the caller inside a scope that has one; start the work outside it." }
        // Only a host principal acts in a tenant other than its own (by switching); a user or agent never does.
        check(caller == null || caller.isHost || caller.tenantId == tenantId) {
            "A user or agent can act only in its own tenant; only a host principal switches tenants."
        }
        var carrier: ScopedValue.Carrier? = null
        if (tenantId != null) carrier = ScopedValue.where(TENANT, tenantId)
        if (caller != null) carrier = carrier?.where(CALLER, caller) ?: ScopedValue.where(CALLER, caller)
        // Not `carrier?.call(...) ?: block()`: a block that returns null would then run twice.
        if (carrier == null) return block()
        return carrier.call<T, RuntimeException> { block() }
    }

    /** Runs [block] in [tenantId], keeping the current caller. Background code uses it to set the tenant explicitly. */
    public fun <T> inTenant(
        tenantId: UUID,
        block: () -> T,
    ): T = run(tenantId, currentCaller, block)
}
