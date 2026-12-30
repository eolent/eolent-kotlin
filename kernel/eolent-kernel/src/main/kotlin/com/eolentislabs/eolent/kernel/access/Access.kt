package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID

/**
 * The stored grants, as the identity module keeps them. The kernel computes effective permissions from them; the
 * administrator roles are not stored as grants but computed from the catalog when a check is made (section 2).
 */
public interface RoleGrants {
    /** The union of the permissions granted to the roles that [principalId] has in [tenantId] (a user or an agent). */
    public fun tenantGrants(
        tenantId: UUID,
        principalId: UUID,
    ): Set<PermissionName>

    /** True when the user [userId] has the tenant administrator role in [tenantId]. Never true for an agent. */
    public fun isTenantAdministrator(
        tenantId: UUID,
        userId: UUID,
    ): Boolean

    /**
     * True when the user [userId] is an **active** user of [tenantId]: the one condition of the built-in
     * Everyone role (section 2). An invited or a disabled user, an agent and an unknown id are not. Answered
     * locally, never by an external source. The default is false, for a source that knows no users: nobody then
     * holds the Everyone permissions. The default keeps existing implementations compiling; an implementation
     * that knows the tenant's users MUST override it, or every active user silently loses the Everyone
     * permissions.
     */
    public fun isActiveUser(
        tenantId: UUID,
        userId: UUID,
    ): Boolean = false

    /** The union of the permissions granted to the host-level roles of the host principal [principalId]. */
    public fun hostGrants(principalId: UUID): Set<PermissionName>

    /** True when the host principal holds the built-in host administrator role, where the implementation has one. */
    public fun isHostAdministrator(principalId: UUID): Boolean
}

/**
 * Effective permissions and permission checks (hub `spec/permissions.md` sections 1 and 2): exact match, no hierarchy,
 * administrators and the Everyone role computed from [catalog] at check time, an agent bounded by the user it acts for, host permissions
 * only for host principals, and only declared permissions counted.
 *
 * [hostTenantPermissions] (off by default) lets a host principal's host-level roles name tenant permissions, which
 * then count while it acts within a tenant, so an operator that may switch tenants can read a tenant's data there. Only
 * host-level roles count: a grant stored for a tenant never reaches a host principal.
 *
 * [boundCreates] refuses the create of a `boundTenant` entity outside its bound tenant.
 */
public class AccessEvaluator(
    private val catalog: PermissionCatalog,
    private val grants: RoleGrants,
    private val hostTenantPermissions: Boolean = false,
    private val boundCreates: BoundCreatePermissions? = null,
) {
    /**
     * What [caller] passes a check with in [tenantId]: the access endpoint's `permissions`. It is what
     * [effectivePermissions] gives, without the permissions that pass no check in this tenant.
     */
    public fun usablePermissions(
        caller: Caller,
        tenantId: UUID?,
    ): Set<PermissionName> = effectivePermissions(caller, tenantId).filterTo(sortedSetOf()) { boundCreates?.refuses(it, tenantId) != true }

    /**
     * What [caller] holds when it acts in [tenantId] (null: no tenant, host principals only). This is the "holds" of
     * ADR 0011. Sorted.
     */
    public fun effectivePermissions(
        caller: Caller,
        tenantId: UUID?,
    ): Set<PermissionName> =
        when (caller.kind) {
            PrincipalKind.HOST -> host(caller.id, tenantId)
            PrincipalKind.USER -> user(caller, requireOwnTenant(caller, tenantId))
            PrincipalKind.AGENT -> agent(caller, requireOwnTenant(caller, tenantId))
        }

    /** True when [caller] holds [permission] in [tenantId]. Checking an undeclared permission is an error. */
    public fun holds(
        caller: Caller,
        tenantId: UUID?,
        permission: PermissionName,
    ): Boolean {
        catalog.definitionOf(permission)
        if (boundCreates?.refuses(permission, tenantId) == true) return false
        // An Everyone permission is answered here, locally: with an external grant source the check then needs no call to
        // it, so an outage of the source does not block it (section 2). Any other check goes the ordinary way.
        if (heldThroughEveryone(caller, tenantId, permission)) return true
        return permission in effectivePermissions(caller, tenantId)
    }

    /** The operation check (`x-eolent-permission`): refuses with `403 Eolent.Forbidden`, which never names the permission. */
    public fun demand(
        caller: Caller,
        tenantId: UUID?,
        permission: PermissionName,
    ) {
        if (!holds(caller, tenantId, permission)) throw PlatformException(PlatformErrors.FORBIDDEN)
    }

    // True only when the Everyone role gives [permission] to [caller] now: an active user of its own tenant holds it; an agent
    // holds it when the user it acts for is active and the permission was granted to the agent itself (the intersection).
    private fun heldThroughEveryone(
        caller: Caller,
        tenantId: UUID?,
        permission: PermissionName,
    ): Boolean {
        if (permission !in catalog.everyonePermissions || tenantId == null || tenantId != caller.tenantId) return false
        return when (caller.kind) {
            PrincipalKind.USER -> {
                grants.isActiveUser(tenantId, caller.id)
            }

            PrincipalKind.AGENT -> {
                caller.onBehalfOf?.let { grants.isActiveUser(tenantId, it) } == true &&
                    permission in declared(grants.tenantGrants(tenantId, caller.id), PermissionScope.TENANT)
            }

            PrincipalKind.HOST -> {
                false
            }
        }
    }

    private fun host(
        principalId: UUID,
        tenantId: UUID?,
    ): Set<PermissionName> {
        val granted = if (grants.isHostAdministrator(principalId)) catalog.hostPermissions else grants.hostGrants(principalId)
        val host = declared(granted, PermissionScope.HOST)
        if (!hostTenantPermissions || tenantId == null) return host
        return (host + declared(grants.hostGrants(principalId), PermissionScope.TENANT)).toSortedSet()
    }

    private fun user(
        caller: Caller,
        tenantId: UUID,
    ): Set<PermissionName> {
        if (grants.isTenantAdministrator(tenantId, caller.id)) return catalog.tenantPermissions
        val granted = declared(grants.tenantGrants(tenantId, caller.id), PermissionScope.TENANT)
        // The Everyone role: every active user, evaluated now and not stored (section 2). No query when no module declares one.
        if (catalog.everyonePermissions.isEmpty() || !grants.isActiveUser(tenantId, caller.id)) return granted
        return (granted + catalog.everyonePermissions).toSortedSet()
    }

    private fun agent(
        caller: Caller,
        tenantId: UUID,
    ): Set<PermissionName> {
        // At most what the user holds, and only what was granted to the agent itself; never an administrator.
        val userId = checkNotNull(caller.onBehalfOf) { "An agent always acts on behalf of a user (Caller)." }
        val forUser = user(Caller(PrincipalKind.USER, userId, tenantId), tenantId)
        val own = declared(grants.tenantGrants(tenantId, caller.id), PermissionScope.TENANT)
        return own.filterTo(sortedSetOf()) { it in forUser }
    }

    private fun requireOwnTenant(
        caller: Caller,
        tenantId: UUID?,
    ): UUID {
        require(tenantId != null && tenantId == caller.tenantId) { "A user or agent holds permissions only in its own tenant." }
        return tenantId
    }

    // A grant of a permission that no installed module declares any more, or of the wrong scope, counts for nothing.
    private fun declared(
        names: Set<PermissionName>,
        scope: PermissionScope,
    ): Set<PermissionName> = names.filterTo(sortedSetOf()) { it in catalog && catalog.definitionOf(it).scope == scope }
}
