package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.IdentityEvents
import com.eolentislabs.eolent.identity.contracts.RoleAssignmentEventData
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.GivenPermission
import com.eolentislabs.eolent.kernel.access.GrantRule
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** What the use cases of the users share: the rule of the grantor, the rule of the last administrator, saving, the audit. */
public class UserRules(
    private val stores: IdentityStores,
    private val roles: RoleQueries,
    private val clock: Clock,
    private val audit: AuditTrail? = null,
) {
    /** A grantor gives only what they hold (ADR 0011): every permission of each role, all of them for the administrator role. */
    public fun requireHeld(
        held: Set<PermissionName>,
        given: Collection<Role>,
    ) {
        val permissions =
            roles
                .permissionsOf(given)
                .values
                .flatten()
                .distinct()
                .sorted()
        GrantRule.requireHeld(held, permissions.map { GivenPermission(PermissionName(it)) })
    }

    /**
     * Disabling or enabling an administrator takes or gives back what the administrator role holds: it needs what giving
     * that role needs (every tenant permission), so a user manager can neither demote nor restore an administrator.
     */
    public fun requireMayChangeAdministrator(
        held: Set<PermissionName>,
        user: Principal,
    ) {
        val admin = stores.roles.administrator() ?: return
        if (admin.id in stores.assignments.roleIdsOf(listOf(user.id))[user.id].orEmpty()) requireHeld(held, listOf(admin))
    }

    /**
     * The tenant keeps an administrator who can act: while it has an active one, the last active one does not leave,
     * whoever else is invited (an invited administrator has not signed in and cannot act); and it never ends up with none.
     * Called before [leaving] gives up the administrator role or is disabled, in a serializable transaction.
     */
    public fun ensureAnotherAdministrator(leaving: Principal) {
        val admin = stores.roles.administrator() ?: return
        if (admin.id !in stores.assignments.roleIdsOf(listOf(leaving.id))[leaving.id].orEmpty()) return
        val active = stores.assignments.countHolders(admin.id, setOf(PrincipalStatus.ACTIVE))
        val holders = stores.assignments.countHolders(admin.id, setOf(PrincipalStatus.ACTIVE, PrincipalStatus.INVITED))
        val activeAfter = active - if (leaving.status == PrincipalStatus.ACTIVE) 1 else 0
        val holdersAfter = holders - if (leaving.status != PrincipalStatus.DISABLED) 1 else 0
        if ((active > 0 && activeAfter == 0) || holdersAfter == 0) throw UserService.lastAdministrator()
    }

    /**
     * Runs [work] serializable, as the rule of the last administrator needs, and again from a fresh read when it lost a
     * race: on the serializable check, or on a user's version (a concurrent change of the same user). These operations
     * have no precondition, so a lost race is never their answer: `503 Eolent.Unavailable` when it does not end.
     */
    public fun <T> serializable(
        unitOfWork: UnitOfWork,
        work: (Outbox) -> T,
    ): T {
        repeat(MAX_ATTEMPTS - 1) {
            try {
                return unitOfWork.runSerializable(work)
            } catch (_: ConcurrencyConflictException) {
                // Lost: the next attempt reads afresh.
            }
        }
        return try {
            unitOfWork.runSerializable(work)
        } catch (lost: ConcurrencyConflictException) {
            throw PlatformException(PlatformErrors.UNAVAILABLE, "The change lost a race in every attempt.", lost)
        }
    }

    /** Saves a changed user with a new version; a concurrent change of it is a lost race, repeated from a fresh read. */
    public fun save(user: Principal) {
        val expected = user.version
        user.updatedAt = now()
        user.version = newVersion()
        if (!stores.principals.update(user, expected)) throw ConcurrencyConflictException()
    }

    internal fun assigned(
        outbox: Outbox,
        user: Principal,
        roleId: UUID,
    ) {
        outbox.publish(IdentityEvents.ROLE_ASSIGNED, RoleAssignmentEventData(user.id, roleId), user.id.toString())
    }

    internal fun unassigned(
        outbox: Outbox,
        user: Principal,
        roleId: UUID,
    ) {
        outbox.publish(IdentityEvents.ROLE_UNASSIGNED, RoleAssignmentEventData(user.id, roleId), user.id.toString())
    }

    /** The audit entry of a change of [user]: what the API shows, less the version and the time of the change. */
    internal fun record(
        outbox: Outbox,
        kind: AuditKind,
        user: Principal,
        before: ObjectNode?,
        roleIds: List<UUID>? = null,
        actorExtensions: Map<String, String> = emptyMap(),
    ) {
        audit?.recordChange(
            outbox,
            MODULE,
            ENTITY,
            kind,
            user.id.toString(),
            AuditChanges.between(before, shown(user, roleIds)),
            actorExtensions = actorExtensions,
        )
    }

    /**
     * What the audit entry of a move or a reset shows: [shown] with the issuer and subject, which the API does not show.
     * They are in the entry so that it says where the person was and where they went.
     */
    internal fun shownWithBinding(user: Principal): ObjectNode =
        shown(user).also { node ->
            node.put("issuer", user.issuer)
            node.put("subject", user.subject)
        }

    /** The audit entry of a change of [user] that includes its binding to the identity provider. */
    internal fun recordWithBinding(
        outbox: Outbox,
        user: Principal,
        before: ObjectNode,
    ) {
        audit?.recordChange(
            outbox,
            MODULE,
            ENTITY,
            AuditKind.UPDATE,
            user.id.toString(),
            AuditChanges.between(before, shownWithBinding(user)),
        )
    }

    /** What the API shows of [user], with its roles ([roleIds], or read from the store). */
    internal fun shown(
        user: Principal,
        roleIds: List<UUID>? = null,
    ): ObjectNode {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("id", user.id.toString())
                .put("email", user.email)
                .put("displayName", user.displayName)
                .put("status", user.status.apiName)
                .put("source", user.source)
                .put("createdAt", user.createdAt.toString())
        val roles = roleIds ?: stores.assignments.roleIdsOf(listOf(user.id))[user.id].orEmpty()
        node.putArray("roleIds").also { array -> roles.forEach { array.add(it.toString()) } }
        return node
    }

    internal fun emailTaken(email: String) = ModuleException(UserService.EMAIL_TAKEN, "The address is taken.", mapOf("email" to email))

    // Microseconds: what both databases keep.
    internal fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    internal companion object {
        const val MODULE = "identity"
        const val ENTITY = "Principal"
        const val MAX_ATTEMPTS = 5

        fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")
    }
}
