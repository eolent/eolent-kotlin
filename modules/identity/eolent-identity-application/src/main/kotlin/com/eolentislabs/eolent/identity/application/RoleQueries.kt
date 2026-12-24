package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import java.util.UUID

/** The reads of the roles of the current tenant. They go to the stores directly. */
public class RoleQueries(
    private val stores: IdentityStores,
    private val catalog: PermissionCatalog,
) {
    /** One role; `404` when the tenant has none with [id]. */
    public fun get(id: UUID): Role = stores.roles.get(id) ?: throw NotFoundException()

    public fun list(
        limit: Int,
        after: RolePosition?,
        ascending: Boolean,
    ): RolePage = stores.roles.list(limit, after, ascending)

    public fun count(): Int = stores.roles.count()

    /**
     * The permissions of each role, sorted: the administrator role holds every tenant permission of the installed modules,
     * computed now, so a module installed later is included.
     */
    public fun permissionsOf(roles: Collection<Role>): Map<UUID, List<String>> {
        val granted = stores.grants.permissionsOf(roles.filterNot { it.isAdministrator }.map { it.id })
        val all = catalog.tenantPermissions.map { it.toString() }.sorted()
        return roles.associate { it.id to if (it.isAdministrator) all else granted[it.id].orEmpty() }
    }
}

/**
 * The [RoleGrants] of the permission checks (hub `spec/permissions.md` section 1) from the roles the identity module
 * keeps: a principal holds the permissions of the roles it was given in the tenant, and is the tenant's administrator when
 * it holds the administrator role. A host operator holds the permissions of its host roles ([host]), and is the host
 * administrator when it holds that role; a disabled user or operator holds nothing. A grant that names a permission no
 * installed module declares counts for nothing (the evaluator drops it).
 */
public class IdentityRoleGrants(
    private val assignments: RoleAssignmentStore,
    private val host: HostRoleAssignmentStore? = null,
) : RoleGrants {
    override fun tenantGrants(
        tenantId: UUID,
        principalId: UUID,
    ): Set<PermissionName> =
        assignments
            .permissionsOf(tenantId, principalId)
            .mapNotNull {
                runCatching { PermissionName(it) }.getOrNull()
            }.toSet()

    override fun isTenantAdministrator(
        tenantId: UUID,
        userId: UUID,
    ): Boolean = assignments.isAdministrator(tenantId, userId)

    override fun isActiveUser(
        tenantId: UUID,
        userId: UUID,
    ): Boolean = assignments.isActiveUser(tenantId, userId)

    override fun hostGrants(principalId: UUID): Set<PermissionName> =
        host
            ?.permissionsOf(principalId)
            .orEmpty()
            .mapNotNull { runCatching { PermissionName(it) }.getOrNull() }
            .toSet()

    override fun isHostAdministrator(principalId: UUID): Boolean = host?.isAdministrator(principalId) ?: false
}
