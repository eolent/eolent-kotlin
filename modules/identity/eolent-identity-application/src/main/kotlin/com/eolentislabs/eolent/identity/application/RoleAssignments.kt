package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.IdentityEvents
import com.eolentislabs.eolent.identity.contracts.UserEventData
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/**
 * Who holds which role in the current tenant (hub `spec/permissions.md` section 2): giving and taking roles, the first
 * administrator of a tenant, and the development seed.
 */
public class RoleAssignments(
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val rules: UserRules,
    private val roles: RoleService,
    private val catalog: PermissionCatalog,
) {
    /**
     * Gives a role to a user. The caller must hold every permission of the role ([held]), also when the user holds it
     * already: the check comes first, like any other. A user who holds the role already is left as it is.
     */
    public fun assign(
        userId: UUID,
        roleId: UUID,
        held: Set<PermissionName>,
    ): Principal =
        unitOfWork.runRetryingConflicts { outbox ->
            val user = stores.principals.get(userId) ?: throw NotFoundException()
            val role = assignable(roleId)
            rules.requireHeld(held, listOf(role))
            val before = rules.shown(user)
            // The user's new version is saved first: a concurrent change of its roles waits for this one, loses the
            // version check and is repeated from a fresh read.
            if (role.id in roleIdsOf(user)) {
                // Held from groups only: now given by hand too, so the groups no longer take it.
                stores.groupRoles.markByHand(user.id, role.id)
            } else {
                rules.save(user)
                stores.assignments.add(user.id, role.id, rules.now())
                rules.assigned(outbox, user, role.id)
                rules.record(outbox, AuditKind.UPDATE, user, before)
            }
            user
        }

    /**
     * Takes a role from a user; one it does not hold changes nothing. Taking the administrator role needs what giving it
     * needs (a role manager cannot demote administrators), and the last administrator who can act keeps it. One
     * serializable transaction, so two requests that take it from two administrators cannot both pass the check.
     */
    public fun unassign(
        userId: UUID,
        roleId: UUID,
        held: Set<PermissionName>,
    ) {
        rules.serializable(unitOfWork) { outbox ->
            val user = stores.principals.get(userId) ?: throw NotFoundException()
            val role = assignable(roleId)
            if (role.isAdministrator) rules.requireHeld(held, listOf(role))
            if (role.id in roleIdsOf(user)) {
                if (role.isAdministrator) rules.ensureAnotherAdministrator(user)
                val before = rules.shown(user)
                rules.save(user)
                stores.assignments.remove(user.id, role.id)
                rules.unassigned(outbox, user, role.id)
                rules.record(outbox, AuditKind.UPDATE, user, before)
            }
        }
    }

    /**
     * The first administrator a `single` deployment is configured with: [email] is invited to the administrator role of
     * the current tenant, once. An address that already has an invitation or a user is left as it is, so a start never
     * gives the role back to someone it was taken from.
     */
    public fun inviteFirstAdministrator(
        email: String,
        outbox: Outbox,
    ) {
        if (stores.principals.findByEmail(Principal.normalizeEmail(email)) == null) stageAdministrator(email, outbox)
    }

    /**
     * The first administrator of the current tenant, in the caller's unit of work: a user with the address who holds
     * the administrator role; a user the tenant knows by the address gets the role, and is enabled again when it was
     * disabled. Idempotent, as the event that leads
     * here is delivered at least once. Not bound by the grantor's rule: no tenant caller gives it.
     */
    public fun stageAdministrator(
        email: String,
        outbox: Outbox,
    ) {
        val admin = roles.ensureAdministratorRole(outbox)
        val address = Principal.normalizeEmail(email)
        val now = rules.now()
        val user =
            stores.principals.findByEmail(address)
                ?: Principal(
                    ids.next(),
                    TenantContext.requireTenantId(),
                    address,
                    null,
                    PrincipalStatus.INVITED,
                    Principal.SOURCE_INVITED,
                    null,
                    null,
                    null,
                    now,
                    now,
                    UserRules.newVersion(),
                ).also {
                    stores.principals.add(it)
                    outbox.publish(IdentityEvents.USER_INVITED, UserEventData(it.id), it.id.toString())
                    rules.record(outbox, AuditKind.CREATE, it, null, emptyList())
                }
        val holds = admin.id in roleIdsOf(user)
        // The invitation is what gives the tenant an administrator who can act: a disabled user with the address is
        // enabled again (invited, or active when it has signed in before), with its own event.
        val disabled = user.status == PrincipalStatus.DISABLED
        if (!holds || disabled) {
            val before = rules.shown(user)
            if (disabled) user.status = if (user.subject == null) PrincipalStatus.INVITED else PrincipalStatus.ACTIVE
            rules.save(user)
            if (disabled) outbox.publish(IdentityEvents.USER_ENABLED, UserEventData(user.id), user.id.toString())
            if (!holds) {
                stores.assignments.add(user.id, admin.id, now)
                rules.assigned(outbox, user, admin.id)
            }
            rules.record(outbox, AuditKind.UPDATE, user, before)
        }
    }

    /**
     * A user of the development seed, in the current tenant: an active user with the given id, holding the administrator
     * role or a role of its own with exactly [permissions]. The configuration is the truth at every start: a permission
     * it no longer lists is taken from the seed role, and the user holds the one of the two roles it names now (other
     * roles given to it through the API stay). Idempotent. Never for a request: the host refuses it in production.
     */
    public fun seed(
        principalId: UUID,
        email: String,
        administrator: Boolean,
        permissions: Collection<String>,
        disabled: Boolean = false,
        displayName: String? = null,
    ) {
        unitOfWork.run { outbox ->
            val now = rules.now()
            val user =
                stores.principals.get(principalId)
                    ?: Principal(
                        principalId,
                        TenantContext.requireTenantId(),
                        Principal.normalizeEmail(email),
                        displayName,
                        if (disabled) PrincipalStatus.DISABLED else PrincipalStatus.ACTIVE,
                        Principal.SOURCE_SEED,
                        null,
                        null,
                        null,
                        now,
                        now,
                        UserRules.newVersion(),
                    ).also(stores.principals::add)
            val admin = roles.ensureAdministratorRole(outbox).id
            val own = seedRole("${Role.SEED_PREFIX}$principalId", if (administrator) emptyList() else permissions).id
            val (wanted, other) = if (administrator) admin to own else own to admin
            if (wanted !in roleIdsOf(user)) stores.assignments.add(user.id, wanted, now)
            stores.assignments.remove(user.id, other)
        }
    }

    // The role of a seeded user, with the permissions listed: only permissions an installed module declares with tenant
    // scope, as for any tenant role.
    private fun seedRole(
        name: String,
        permissions: Collection<String>,
    ): Role {
        permissions.forEach { permission ->
            val known = runCatching { PermissionName(permission) }.getOrNull()?.takeIf { it in catalog }
            check(known != null && catalog.definitionOf(known).scope == PermissionScope.TENANT) {
                "The identity seed grants \"$permission\", which no installed module declares as a permission of tenant scope."
            }
        }
        val now = rules.now()
        val role =
            stores.roles.findByName(Role.normalize(name))
                ?: Role(ids.next(), TenantContext.requireTenantId(), name, null, false, now, now, UserRules.newVersion())
                    .also(stores.roles::add)
        val current = stores.grants.permissionsOf(listOf(role.id))[role.id].orEmpty()
        permissions.distinct().filter { it !in current }.forEach { stores.grants.add(role.id, it, now) }
        current.filter { it !in permissions }.forEach { stores.grants.remove(role.id, it) }
        return role
    }

    // The built-in Everyone role is held by every active user and is never given or taken (`409 Identity.Roles.SystemRole`, as
    // for a change of the administrator role); it is not stored, so no store finds it.
    private fun assignable(roleId: UUID): Role {
        if (roleId == Role.EVERYONE_ID) throw ModuleException(RoleService.SYSTEM_ROLE)
        return stores.roles.get(roleId) ?: throw NotFoundException()
    }

    private fun roleIdsOf(user: Principal): List<UUID> = stores.assignments.roleIdsOf(listOf(user.id))[user.id].orEmpty()
}
