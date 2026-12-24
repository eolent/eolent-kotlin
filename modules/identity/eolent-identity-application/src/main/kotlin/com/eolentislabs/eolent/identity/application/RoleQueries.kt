package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/** The reads of the roles of the current tenant. They go to the stores directly. */
public class RoleQueries(
    private val stores: IdentityStores,
    private val catalog: PermissionCatalog,
) {
    /** One role; `404` when the tenant has none with [id]. The built-in Everyone role has [Role.EVERYONE_ID] in every tenant. */
    public fun get(id: UUID): Role = if (id == Role.EVERYONE_ID) everyone() else stores.roles.get(id) ?: throw NotFoundException()

    /**
     * A page of the roles in the order of the list (created, then id). The Everyone role is not stored: it is listed as if
     * it had been created at the epoch, so it comes before every stored role when ascending and after them when descending.
     */
    public fun list(
        limit: Int,
        after: RolePosition?,
        ascending: Boolean,
    ): RolePage {
        if (ascending) {
            if (after != null) return stores.roles.list(limit, after, true)
            // The first page starts with Everyone; the stored roles fill the rest of it.
            if (limit == 1) return RolePage(listOf(everyone()), stores.roles.count() > 0)
            val page = stores.roles.list(limit - 1, null, true)
            return RolePage(listOf(everyone()) + page.items, page.hasMore)
        }
        val page = stores.roles.list(limit, after, false)
        return when {
            page.hasMore -> page

            // The last page ends with Everyone; a full page leaves it for the next one.
            page.items.size < limit -> RolePage(page.items + everyone(), false)

            else -> RolePage(page.items, true)
        }
    }

    /** The number of roles, the Everyone role included. */
    public fun count(): Int = stores.roles.count() + 1

    private fun everyone(): Role = EveryoneRole.of(TenantContext.requireTenantId(), catalog)

    /**
     * The permissions of each role, sorted: the administrator role holds every tenant permission of the installed modules,
     * computed now, so a module installed later is included; the Everyone role holds those the modules declare as held by
     * everyone.
     */
    public fun permissionsOf(roles: Collection<Role>): Map<UUID, List<String>> {
        val granted = stores.grants.permissionsOf(roles.filterNot { it.isAdministrator || it.isEveryone }.map { it.id })
        val all = catalog.tenantPermissions.map { it.toString() }.sorted()
        val everyone = EveryoneRole.permissions(catalog)
        return roles.associate {
            it.id to
                when {
                    it.isAdministrator -> all
                    it.isEveryone -> everyone
                    else -> granted[it.id].orEmpty()
                }
        }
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
