package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import java.time.Instant
import java.util.UUID

/** Where a page of host operators or host roles starts: after the row created at [createdAt] with [id]. */
public data class HostPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of host operators, and whether more follow. */
public data class HostOperatorPage(
    val items: List<HostOperator>,
    val hasMore: Boolean,
)

/** A page of host roles, and whether more follow. */
public data class HostRolePage(
    val items: List<HostRole>,
    val hasMore: Boolean,
)

/** The operators of the deployment. Host-level data: no tenant is involved. */
public interface HostOperatorStore {
    public fun get(id: UUID): HostOperator?

    /** The operator of the identity provider's [issuer] and [subject], compared exactly. */
    public fun findBySubject(
        issuer: String,
        subject: String,
    ): HostOperator?

    public fun list(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostOperatorPage

    public fun count(): Int

    /** Adds an operator; an issuer and subject that are registered are a unique violation of [SUBJECT_CONSTRAINT]. */
    public fun add(hostOperator: HostOperator)

    /** Saves [hostOperator] if its row still has [expectedVersion]; false when another change came first. */
    public fun update(
        hostOperator: HostOperator,
        expectedVersion: String,
    ): Boolean

    /** Writes [at] as the operator's last sign-in unless it is disabled or its time is after [notBefore]; the version stays. */
    public fun touch(
        id: UUID,
        at: Instant,
        notBefore: Instant,
    ): Boolean

    public companion object {
        public const val SUBJECT_CONSTRAINT: String = "uq_eolent_identity_host_operator_subject"
    }
}

/** The host roles of the deployment. */
public interface HostRoleStore {
    public fun get(id: UUID): HostRole?

    public fun findByName(normalizedName: String): HostRole?

    /** The built-in host administrator role, once the bootstrap or the seed made it. */
    public fun administrator(): HostRole?

    public fun list(
        limit: Int,
        after: HostPosition?,
        ascending: Boolean,
    ): HostRolePage

    public fun count(): Int

    /** Adds a role; a name that is taken is a unique violation of [NAME_CONSTRAINT]. */
    public fun add(role: HostRole)

    /** Saves the role's new version if its row still has [expectedVersion]; false when another change came first. */
    public fun update(
        role: HostRole,
        expectedVersion: String,
    ): Boolean

    public fun remove(id: UUID)

    public companion object {
        public const val NAME_CONSTRAINT: String = "uq_eolent_identity_host_role_name"
    }
}

/** The permissions granted to host roles. */
public interface HostRoleGrantStore {
    /** The permissions of each of [roleIds], sorted. */
    public fun permissionsOf(roleIds: Collection<UUID>): Map<UUID, List<String>>

    /** Adds a grant; one that exists is a lost race ([com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException]). */
    public fun add(
        roleId: UUID,
        permission: String,
        at: Instant,
    )

    public fun remove(
        roleId: UUID,
        permission: String,
    ): Boolean

    public fun removeAll(roleId: UUID)
}

/** Who holds which host role. */
public interface HostRoleAssignmentStore {
    /** The roles each of [operatorIds] holds, sorted. */
    public fun roleIdsOf(operatorIds: Collection<UUID>): Map<UUID, List<UUID>>

    /** Gives the role; false when the operator holds it, a lost race when a parallel change gave it first. */
    public fun add(
        operatorId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean

    public fun remove(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean

    /** How many operators hold the role, all of them or only the active ones. */
    public fun countHolders(
        roleId: UUID,
        activeOnly: Boolean,
    ): Int

    /** The permissions the roles of an active operator grant; none for a disabled one or for no operator. */
    public fun permissionsOf(operatorId: UUID): Set<String>

    /** Whether an active operator holds the host administrator role. */
    public fun isAdministrator(operatorId: UUID): Boolean
}

/** The stores of the host side. */
public data class HostStores(
    val operators: HostOperatorStore,
    val roles: HostRoleStore,
    val grants: HostRoleGrantStore,
    val assignments: HostRoleAssignmentStore,
    val groupRoles: HostGroupRoleStore,
)

/** The host roles operators hold from the groups of their tokens, next to those given by hand (hub `spec/permissions.md` section 2). */
public interface HostGroupRoleStore {
    /**
     * Records [groupRoles] as what the groups of a token issued at [issuedAt] (seconds) call for, for the operator
     * [operatorId], unless a token issued at the same time or later was recorded before; false then.
     */
    public fun claim(
        operatorId: UUID,
        groupRoles: String,
        issuedAt: Long,
    ): Boolean

    /** The host roles [operatorId] holds from groups. */
    public fun rolesOf(operatorId: UUID): Set<UUID>

    /** How many operators hold [roleId] from groups. */
    public fun countHolders(roleId: UUID): Int

    /**
     * What the groups of the last token reconciled called for, as [claim] recorded it; null before the first. Read with a
     * row lock held to the end of the transaction, so a parallel reconcile of the same principal waits and then reads
     * what this one recorded: the stored set and the assignments never fall out of step.
     */
    public fun reconciled(operatorId: UUID): String?

    /** Gives [roleId] to [operatorId] from groups: a new assignment, or one given by hand that the groups now also call for. */
    public fun add(
        operatorId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean

    /** Takes what the groups gave of [roleId]; true when the operator no longer holds the role. */
    public fun remove(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean

    /** Marks an assignment from groups as given by hand too; false when there is none or it is by hand already. */
    public fun markByHand(
        operatorId: UUID,
        roleId: UUID,
    ): Boolean
}
