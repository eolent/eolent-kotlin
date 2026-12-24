package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.IdentityEvents
import com.eolentislabs.eolent.identity.contracts.RoleEventData
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.GivenPermission
import com.eolentislabs.eolent.kernel.access.GrantRule
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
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
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** The request to create a role. */
public data class CreateRole(
    val name: String?,
    val description: String? = null,
)

/** A change of a role (JSON Merge Patch): a null property is left alone. */
public data class UpdateRole(
    val name: String? = null,
    val description: String? = null,
)

/**
 * The changes of the roles of the current tenant (hub `spec/permissions.md` section 2): each validates, changes and
 * commits through the [UnitOfWork], with its event and its audit entry. The built-in administrator role is never
 * changed. Granting follows hub ADR 0011: a caller gives only permissions it holds.
 */
public class RoleService(
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val catalog: PermissionCatalog,
    private val ids: IdGenerator,
    private val clock: Clock,
    audit: AuditTrail? = null,
) {
    private val auditing = RoleAudit(audit)
    private val names = RoleNames(stores.roles)

    /** Creates a role with no permissions. */
    public fun create(request: CreateRole): Role {
        RoleValidation.check(request.name, request.description, nameRequired = true)
        val name = checkNotNull(request.name).trim()
        return names.deciding(name) {
            unitOfWork.run { outbox ->
                names.ensureFree(name, null)
                val now = now()
                val role =
                    Role(ids.next(), TenantContext.requireTenantId(), name, clean(request.description), false, now, now, newVersion())
                stores.roles.add(role)
                outbox.publish(IdentityEvents.ROLE_CREATED, RoleEventData(role.id, role.name), role.id.toString())
                auditing.record(outbox, AuditKind.CREATE, role, null)
                role
            }
        }
    }

    /** Renames a role or changes its description; [precondition] checks the loaded role first (the `If-Match`). */
    public fun update(
        id: UUID,
        change: UpdateRole,
        precondition: (Role) -> Unit = {},
    ): Role =
        names.deciding(change.name?.trim().orEmpty()) {
            unitOfWork.runRetryingConflicts { outbox ->
                val role = load(id)
                precondition(role)
                ensureNotSystem(role)
                RoleValidation.check(change.name, change.description, nameRequired = false)
                val before = auditing.shown(role, emptyList())
                val version = role.version
                val name = change.name?.trim()
                val renamed = name != null && name != role.name
                val described = change.description != null && clean(change.description) != role.description
                if (renamed) {
                    names.ensureFree(checkNotNull(name), role.id)
                    role.name = name
                }
                if (described) role.description = clean(change.description)
                if (renamed || described) {
                    save(role, version)
                    auditing.record(outbox, AuditKind.UPDATE, role, before)
                }
                role
            }
        }

    /** Deletes a role nobody holds. */
    public fun delete(id: UUID) {
        unitOfWork.run { outbox ->
            val role = load(id)
            ensureNotSystem(role)
            if (stores.assignments.countOf(role.id) > 0) throw ModuleException(IN_USE)
            stores.grants.removeAll(role.id)
            stores.roles.remove(role.id)
            outbox.publish(IdentityEvents.ROLE_DELETED, RoleEventData(role.id, role.name), role.id.toString())
            auditing.record(outbox, AuditKind.DELETE, role, null)
        }
    }

    /**
     * Grants [permissions] to a role, all or nothing: each must be a declared permission of tenant scope, and the caller
     * must hold each ([held], its effective permissions in the tenant). One the role has already is left as it is.
     */
    public fun grant(
        id: UUID,
        permissions: List<String>?,
        held: Set<PermissionName>,
    ): Role =
        unitOfWork.runRetryingConflicts { outbox ->
            val role = load(id)
            ensureNotSystem(role)
            val given = RoleValidation.permissions(permissions, catalog)
            GrantRule.requireHeld(held, given)
            val current = stores.grants.permissionsOf(listOf(role.id))[role.id].orEmpty()
            val added = given.map { it.name.toString() }.distinct().filter { it !in current }
            if (added.isNotEmpty()) {
                // The role's new version is saved first: a concurrent change of its grants waits for this one and then
                // loses the version check, and is repeated from a fresh read.
                changed(outbox, role, current, current + added)
                val now = now()
                added.forEach { stores.grants.add(role.id, it, now) }
            }
            role
        }

    /** Takes [permission] from a role; one the role does not have changes nothing. */
    public fun revoke(
        id: UUID,
        permission: String,
    ) {
        unitOfWork.runRetryingConflicts { outbox ->
            val role = load(id)
            ensureNotSystem(role)
            val current = stores.grants.permissionsOf(listOf(role.id))[role.id].orEmpty()
            if (permission in current) {
                // The version first, as in grant, so concurrent changes of the grants take turns.
                changed(outbox, role, current, current - permission)
                if (!stores.grants.remove(role.id, permission)) throw ConcurrencyConflictException()
            }
        }
    }

    /**
     * The built-in administrator role of the current tenant, created when it does not exist yet, in the caller's
     * transaction when there is one (the subscriber of a new tenant runs it in a unit of work of its own).
     */
    public fun ensureAdministratorRole(outbox: Outbox): Role {
        stores.roles.administrator()?.let { return it }
        val now = now()
        val description = "Holds every permission of the installed modules. It cannot be changed or deleted."
        val role = Role(ids.next(), TenantContext.requireTenantId(), Role.ADMINISTRATOR_NAME, description, true, now, now, newVersion())
        stores.roles.add(role)
        outbox.publish(IdentityEvents.ROLE_CREATED, RoleEventData(role.id, role.name), role.id.toString())
        auditing.record(outbox, AuditKind.CREATE, role, null)
        return role
    }

    // The grants of a role changed: a new version (its ETag shows its permissions), the event, the audit entry.
    private fun changed(
        outbox: Outbox,
        role: Role,
        before: List<String>,
        after: List<String>,
    ) {
        save(role, role.version)
        outbox.publish(IdentityEvents.ROLE_GRANTS_CHANGED, RoleEventData(role.id, role.name), role.id.toString())
        auditing.record(outbox, AuditKind.UPDATE, role, auditing.shown(role, before.sorted()), after.sorted())
    }

    private fun save(
        role: Role,
        expectedVersion: String,
    ) {
        role.updatedAt = now()
        role.version = newVersion()
        if (!stores.roles.update(role, expectedVersion)) throw ConcurrencyConflictException()
    }

    // The built-in Everyone role is not stored: it is made here, so a change of it is refused like one of the administrator role.
    private fun load(id: UUID): Role {
        if (id == Role.EVERYONE_ID) return EveryoneRole.of(TenantContext.requireTenantId(), catalog)
        return stores.roles.get(id) ?: throw NotFoundException()
    }

    private fun ensureNotSystem(role: Role) {
        if (role.isAdministrator || role.isEveryone) throw ModuleException(SYSTEM_ROLE)
    }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    public companion object {
        public val NAME_TAKEN: ErrorType = ErrorType(ErrorCode.module("Identity", "Roles", "NameTaken"), 409)
        public val SYSTEM_ROLE: ErrorType = ErrorType(ErrorCode.module("Identity", "Roles", "SystemRole"), 409)
        public val IN_USE: ErrorType = ErrorType(ErrorCode.module("Identity", "Roles", "InUse"), 409)

        internal fun nameTaken(name: String) = ModuleException(NAME_TAKEN, "The role name is taken.", mapOf("name" to name))

        private fun clean(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }

        private fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

/** The checks of the role requests that need no data; every violation is reported at once. */
internal object RoleValidation {
    const val MAX_GRANTS = 200
    private const val MAX_PERMISSION_LENGTH = 200

    fun check(
        name: String?,
        description: String?,
        nameRequired: Boolean,
    ) {
        val items = mutableListOf<ValidationItem>()
        when {
            name == null -> if (nameRequired) items += item(PlatformErrors.Items.REQUIRED, "/name")
            name.isBlank() -> items += item(PlatformErrors.Items.REQUIRED, "/name")
            name.trim().length > Role.NAME_LENGTH -> items += item(PlatformErrors.Items.TOO_LONG, "/name")
        }
        if (description != null &&
            description.trim().length > Role.DESCRIPTION_LENGTH
        ) {
            items += item(PlatformErrors.Items.TOO_LONG, "/description")
        }
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    /**
     * The permissions of a grant request: 1 to [MAX_GRANTS], each a declared permission of [scope]
     * (`Eolent.Validation.UnknownValue` at its pointer otherwise: a host permission is never part of a tenant role, nor
     * a tenant permission of a host role).
     */
    fun permissions(
        permissions: List<String>?,
        catalog: PermissionCatalog,
        scope: PermissionScope = PermissionScope.TENANT,
    ): List<GivenPermission> {
        if (permissions.isNullOrEmpty() || permissions.size > MAX_GRANTS) {
            throw ValidationException(listOf(item(PlatformErrors.Items.INVALID, "/permissions")))
        }
        val items = mutableListOf<ValidationItem>()
        val given = mutableListOf<GivenPermission>()
        permissions.forEachIndexed { index, text ->
            val pointer = "/permissions/$index"
            val name = text.takeIf { it.length <= MAX_PERMISSION_LENGTH }?.let { runCatching { PermissionName(it) }.getOrNull() }
            if (name == null || name !in catalog ||
                catalog.definitionOf(name).scope != scope
            ) {
                items += item(PlatformErrors.Items.UNKNOWN_VALUE, pointer)
            } else {
                given += GivenPermission(name, ProblemLocation.Pointer(pointer))
            }
        }
        if (items.isNotEmpty()) throw ValidationException(items)
        return given
    }

    private fun item(
        code: ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))
}

/** The audit entries of the role changes: the change set of a role is what the API shows, less its version and updatedAt. */
internal class RoleAudit(
    private val audit: AuditTrail?,
) {
    fun record(
        outbox: Outbox,
        kind: AuditKind,
        role: Role,
        before: ObjectNode?,
        permissions: List<String>? = null,
    ) {
        val after = if (kind == AuditKind.DELETE) null else shown(role, permissions ?: before?.let { list(it) }.orEmpty())
        audit?.recordChange(outbox, MODULE, ENTITY, kind, role.id.toString(), AuditChanges.between(before, after))
    }

    private fun list(node: ObjectNode): List<String> =
        node
            .get("permissions")
            ?.let { a ->
                (0 until a.size()).map {
                    a.get(it).stringValue()
                }
            }.orEmpty()

    // The change set of a role: what the API shows, less its version and the time of the change.
    fun shown(
        role: Role,
        permissions: List<String>,
    ): ObjectNode {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("id", role.id.toString())
                .put("name", role.name)
                .put("description", role.description)
                .put("isAdministrator", role.isAdministrator)
                .put("createdAt", role.createdAt.toString())
        node.putArray("permissions").also { array -> permissions.forEach(array::add) }
        return node
    }

    private companion object {
        const val MODULE = "identity"
        const val ENTITY = "Role"
    }
}

/** The rule of the role names: one per tenant, ignoring case, and the names of the built-in roles are reserved. */
internal class RoleNames(
    private val roles: RoleStore,
) {
    private val builtInNames = setOf(Role.normalize(Role.ADMINISTRATOR_NAME), Role.normalize(Role.EVERYONE_NAME))

    fun ensureFree(
        name: String,
        self: UUID?,
    ) {
        val normalized = Role.normalize(name)
        val existing = roles.findByName(normalized)
        // The names of the built-in roles are reserved for them, also in a tenant where the administrator role has not been
        // created yet; a tenant that already has a role of its own named Everyone keeps it.
        val reserved =
            (existing == null && normalized in builtInNames) ||
                // The seed's own roles: a seed role keeps its name, nobody else takes one.
                (normalized.startsWith(Role.SEED_PREFIX) && (existing == null || existing.id != self))
        if ((existing != null && existing.id != self) || reserved) throw RoleService.nameTaken(name)
    }

    // A unique index that decided a race is the same conflict the check reports.
    fun <T> deciding(
        name: String,
        work: () -> T,
    ): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == RoleStore.NAME_CONSTRAINT) throw RoleService.nameTaken(name)
            throw violation
        }
}
