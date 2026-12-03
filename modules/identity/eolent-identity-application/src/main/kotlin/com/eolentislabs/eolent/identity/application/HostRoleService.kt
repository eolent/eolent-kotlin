package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.GrantRule
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.util.UUID

/**
 * The host roles of the deployment and their grants (hub ADR 0011). A caller grants only host permissions it holds
 * ([held], its host permissions). The built-in host administrator role holds every host permission and is neither
 * changed nor deleted. Each change commits with its audit entry, which has no tenant.
 */
public class HostRoleService(
    private val stores: HostStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val catalog: PermissionCatalog,
    private val rules: UserRules,
    private val audit: HostAudit,
) {
    /**
     * Creates a host role with no permissions; its name is unique ignoring case, and the administrator's name and names
     * starting with `seed:` (the development seed's) are taken.
     */
    public fun create(
        name: String?,
        description: String?,
    ): HostRole {
        RoleValidation.check(name, description, nameRequired = true)
        val trimmed = checkNotNull(name).trim()
        return nameDecides(trimmed) {
            unitOfWork.run { outbox ->
                // The administrator's name and the seed's names are reserved, also before such a role exists.
                val normalized = Role.normalize(trimmed)
                if (normalized == Role.normalize(HostRole.ADMINISTRATOR_NAME) ||
                    normalized.startsWith(Role.SEED_PREFIX) ||
                    stores.roles.findByName(normalized) != null
                ) {
                    throw nameTaken(trimmed)
                }
                val now = rules.now()
                val role =
                    HostRole(ids.next(), trimmed, description?.trim()?.takeIf { it.isNotEmpty() }, false, now, now, UserRules.newVersion())
                stores.roles.add(role)
                audit.record(outbox, HostAudit.ROLE, AuditKind.CREATE, role.id, null, audit.shown(role, emptyList()))
                role
            }
        }
    }

    // A parallel create took the name: the same conflict the check reports.
    private fun <T> nameDecides(
        name: String,
        work: () -> T,
    ): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == HostRoleStore.NAME_CONSTRAINT) throw nameTaken(name)
            throw violation
        }

    /** Deletes a host role nobody holds; the host administrator role is never deleted. */
    public fun delete(id: UUID) {
        unitOfWork.runRetryingConflicts { outbox ->
            val role = stores.roles.get(id) ?: throw NotFoundException()
            ensureNotSystem(role)
            // The version first: an assignment of the role in parallel waits for this delete and then finds the role gone,
            // or this delete loses and is repeated, finding the role held.
            HostRoleVersions(stores, rules).touch(role)
            if (stores.assignments.countHolders(role.id, activeOnly = false) > 0) throw ModuleException(HostAudit.IN_USE)
            val before = audit.shown(role)
            stores.grants.removeAll(role.id)
            stores.roles.remove(role.id)
            audit.record(outbox, HostAudit.ROLE, AuditKind.DELETE, role.id, before, null)
        }
    }

    /**
     * Grants host permissions to a host role, all or nothing: each a declared permission of host scope, and each held by
     * the caller ([held]), whether or not the role has it already.
     */
    public fun grant(
        id: UUID,
        permissions: List<String>?,
        held: Set<PermissionName>,
    ): HostRole =
        unitOfWork.runRetryingConflicts { outbox ->
            val role = stores.roles.get(id) ?: throw NotFoundException()
            ensureNotSystem(role)
            val given = RoleValidation.permissions(permissions, catalog, PermissionScope.HOST)
            GrantRule.requireHeld(held, given)
            val current = stores.grants.permissionsOf(listOf(role.id))[role.id].orEmpty()
            val added = given.map { it.name.toString() }.distinct().filter { it !in current }
            if (added.isNotEmpty()) {
                // The version first: a concurrent change of the grants waits for this one, loses the version check and is
                // repeated from a fresh read.
                changed(outbox, role, current, (current + added).sorted())
                val now = rules.now()
                added.forEach { stores.grants.add(role.id, it, now) }
            }
            role
        }

    /** Takes [permission] from a host role; one the role does not have changes nothing. */
    public fun revoke(
        id: UUID,
        permission: String,
    ) {
        unitOfWork.runRetryingConflicts { outbox ->
            val role = stores.roles.get(id) ?: throw NotFoundException()
            ensureNotSystem(role)
            val current = stores.grants.permissionsOf(listOf(role.id))[role.id].orEmpty()
            if (permission in current) {
                changed(outbox, role, current, current - permission)
                if (!stores.grants.remove(role.id, permission)) throw ConcurrencyConflictException()
            }
        }
    }

    /** The host administrator role, created when it does not exist yet, in the caller's unit of work. */
    public fun ensureAdministratorRole(outbox: Outbox): HostRole {
        stores.roles.administrator()?.let { return it }
        val now = rules.now()
        val description = "Holds every host permission of the installed modules. It cannot be changed or deleted."
        val role = HostRole(ids.next(), HostRole.ADMINISTRATOR_NAME, description, true, now, now, UserRules.newVersion())
        stores.roles.add(role)
        audit.record(outbox, HostAudit.ROLE, AuditKind.CREATE, role.id, null, audit.shown(role))
        return role
    }

    private fun changed(
        outbox: Outbox,
        role: HostRole,
        before: List<String>,
        after: List<String>,
    ) {
        val expected = role.version
        role.updatedAt = rules.now()
        role.version = UserRules.newVersion()
        if (!stores.roles.update(role, expected)) throw ConcurrencyConflictException()
        audit.record(outbox, HostAudit.ROLE, AuditKind.UPDATE, role.id, audit.shown(role, before), audit.shown(role, after))
    }

    private fun ensureNotSystem(role: HostRole) {
        if (role.isAdministrator) throw ModuleException(HostAudit.SYSTEM_ROLE)
    }

    private fun nameTaken(name: String) = ModuleException(HostAudit.NAME_TAKEN, "The name is taken.", mapOf("name" to name))
}
