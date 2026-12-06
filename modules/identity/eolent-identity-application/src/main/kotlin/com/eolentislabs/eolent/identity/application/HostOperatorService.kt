package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.access.GivenPermission
import com.eolentislabs.eolent.kernel.access.GrantRule
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.util.UUID

/** The request to register a host operator: the identifiers the identity provider sends for the person. */
public data class CreateHostOperator(
    val issuer: String?,
    val subject: String?,
    val displayName: String? = null,
)

/**
 * The operators of the deployment and the host roles they hold (hub ADR 0011). Giving a host role needs a caller who
 * holds every permission of the role ([held]); the host administrator role, every host permission, also to take it or
 * to disable or enable one of its holders. The deployment keeps an active host administrator. A disabled operator holds
 * nothing and its sign-in is refused.
 */
public class HostOperatorService(
    private val stores: HostStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val queries: HostQueries,
    private val rules: UserRules,
    private val audit: HostAudit,
    private val cache: PrincipalCache? = null,
) {
    private val administrators = HostAdministrators(stores, queries)
    private val roles = HostRoleVersions(stores, rules)

    /** Registers an active operator that holds no role until one is given. */
    public fun create(request: CreateHostOperator): HostOperator {
        HostValidation.create(request)
        val issuer = checkNotNull(request.issuer).trim()
        val subject = checkNotNull(request.subject).trim()
        return subjectDecides {
            unitOfWork.run { outbox ->
                if (stores.operators.findBySubject(issuer, subject) != null) throw ModuleException(HostAudit.OPERATOR_EXISTS)
                val now = rules.now()
                val created =
                    HostOperator(
                        ids.next(),
                        issuer,
                        subject,
                        UserValidation.clean(request.displayName),
                        PrincipalStatus.ACTIVE,
                        null,
                        now,
                        now,
                        UserRules.newVersion(),
                    )
                stores.operators.add(created)
                audit.record(outbox, HostAudit.OPERATOR, AuditKind.CREATE, created.id, null, audit.shown(created, emptyList()))
                created
            }
        }
    }

    /** Disables an operator; the last active host administrator is not disabled. Serializable, like the tenant's rule. */
    public fun disable(
        id: UUID,
        held: Set<PermissionName>,
    ): HostOperator =
        rules
            .serializable(unitOfWork) { outbox ->
                val found = queries.operator(id)
                administrators.requireMayChange(held, found)
                if (found.status != PrincipalStatus.DISABLED) {
                    administrators.ensureAnother(found)
                    setStatus(outbox, found, PrincipalStatus.DISABLED)
                }
                found
            }.also { cache?.invalidate(it.id) }

    /** Enables a disabled operator again. */
    public fun enable(
        id: UUID,
        held: Set<PermissionName>,
    ): HostOperator =
        unitOfWork
            .runRetryingConflicts { outbox ->
                val found = queries.operator(id)
                administrators.requireMayChange(held, found)
                if (found.status == PrincipalStatus.DISABLED) setStatus(outbox, found, PrincipalStatus.ACTIVE)
                found
            }.also { cache?.invalidate(it.id) }

    /** Gives a host role; the caller holds every permission of it, also when the operator holds it already. */
    public fun assign(
        operatorId: UUID,
        roleId: UUID,
        held: Set<PermissionName>,
    ): HostOperator =
        unitOfWork.runRetryingConflicts { outbox ->
            val found = queries.operator(operatorId)
            val role = queries.role(roleId)
            administrators.requireHeld(held, role)
            val current = roleIdsOf(found)
            // Held from groups only: now given by hand too, so the groups no longer take it.
            if (role.id in current) stores.groupRoles.markByHand(found.id, role.id)
            if (role.id !in current) {
                // The operator's version first, so parallel changes of its roles take turns, and the role's, so a delete
                // of the role and this assignment take turns too: the later one finds the role gone, or held.
                changed(outbox, found, current, (current + role.id).sorted())
                roles.touch(role)
                stores.assignments.add(found.id, role.id, rules.now())
            }
            found
        }

    /** Takes a host role; the last active host administrator keeps the administrator role. */
    public fun unassign(
        operatorId: UUID,
        roleId: UUID,
        held: Set<PermissionName>,
    ) {
        rules.serializable(unitOfWork) { outbox ->
            val found = queries.operator(operatorId)
            val role = queries.role(roleId)
            // Taking the host administrator role needs what giving it needs; taking another role is not bound.
            if (role.isAdministrator) administrators.requireHeld(held, role)
            val current = roleIdsOf(found)
            if (role.id in current) {
                if (role.isAdministrator) administrators.ensureAnother(found)
                changed(outbox, found, current, current - role.id)
                if (!stores.assignments.remove(found.id, role.id)) throw ConcurrencyConflictException()
            }
        }
    }

    // A unique constraint that decided a race is the same conflict the check reports.
    private fun <T> subjectDecides(work: () -> T): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == HostOperatorStore.SUBJECT_CONSTRAINT) throw ModuleException(HostAudit.OPERATOR_EXISTS)
            throw violation
        }

    private fun setStatus(
        outbox: Outbox,
        found: HostOperator,
        status: PrincipalStatus,
    ) {
        val before = audit.shown(found)
        found.status = status
        save(found)
        audit.record(outbox, HostAudit.OPERATOR, AuditKind.UPDATE, found.id, before, audit.shown(found))
    }

    private fun changed(
        outbox: Outbox,
        found: HostOperator,
        before: List<UUID>,
        after: List<UUID>,
    ) {
        save(found)
        audit.record(outbox, HostAudit.OPERATOR, AuditKind.UPDATE, found.id, audit.shown(found, before), audit.shown(found, after))
    }

    private fun save(found: HostOperator) {
        val expected = found.version
        found.updatedAt = rules.now()
        found.version = UserRules.newVersion()
        if (!stores.operators.update(found, expected)) throw ConcurrencyConflictException()
    }

    private fun roleIdsOf(found: HostOperator): List<UUID> = stores.assignments.roleIdsOf(listOf(found.id))[found.id].orEmpty()
}

/** The checks of a new host operator that need no data; every violation is reported at once. */
internal object HostValidation {
    fun create(request: CreateHostOperator) {
        val items = mutableListOf<ValidationItem>()

        fun check(
            value: String?,
            max: Int,
            pointer: String,
        ) {
            val trimmed = value?.trim()
            when {
                trimmed.isNullOrEmpty() -> items += ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer(pointer))
                trimmed.length > max -> items += ValidationItem(PlatformErrors.Items.TOO_LONG, ProblemLocation.Pointer(pointer))
            }
        }
        check(request.issuer, Principal.ISSUER_LENGTH, "/issuer")
        check(request.subject, Principal.SUBJECT_LENGTH, "/subject")
        if ((request.displayName?.trim()?.length ?: 0) > Principal.DISPLAY_NAME_LENGTH) {
            items += ValidationItem(PlatformErrors.Items.TOO_LONG, ProblemLocation.Pointer("/displayName"))
        }
        if (items.isNotEmpty()) throw ValidationException(items)
    }
}

/**
 * The rules of the host administrator role: giving or taking it, or disabling or enabling one of its holders, needs a
 * caller who holds every host permission, and the deployment keeps an active holder.
 */
internal class HostAdministrators(
    private val stores: HostStores,
    private val queries: HostQueries,
) {
    fun requireHeld(
        held: Set<PermissionName>,
        role: HostRole,
    ) {
        val permissions = queries.permissionsOf(listOf(role))[role.id].orEmpty()
        GrantRule.requireHeld(held, permissions.map { GivenPermission(PermissionName(it)) })
    }

    // Disabling or enabling a host administrator takes or gives back what the role holds: it needs what giving it needs.
    fun requireMayChange(
        held: Set<PermissionName>,
        found: HostOperator,
    ) {
        val admin = stores.roles.administrator() ?: return
        if (admin.id in roleIdsOf(found)) requireHeld(held, admin)
    }

    // Called in a serializable transaction before [leaving] is disabled or gives up the administrator role.
    fun ensureAnother(leaving: HostOperator) {
        val admin = stores.roles.administrator() ?: return
        if (admin.id !in roleIdsOf(leaving) || leaving.status != PrincipalStatus.ACTIVE) return
        if (stores.assignments.countHolders(admin.id, activeOnly = true) <= 1) throw ModuleException(HostAudit.LAST_ADMINISTRATOR)
    }

    private fun roleIdsOf(found: HostOperator): List<UUID> = stores.assignments.roleIdsOf(listOf(found.id))[found.id].orEmpty()
}

/** Saves a host role's new version, so changes that need the role as it is (a delete, an assignment) take turns. */
internal class HostRoleVersions(
    private val stores: HostStores,
    private val rules: UserRules,
) {
    fun touch(role: HostRole) {
        val expected = role.version
        role.updatedAt = rules.now()
        role.version = UserRules.newVersion()
        if (!stores.roles.update(role, expected)) throw ConcurrencyConflictException()
    }
}
