package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import java.time.Instant
import java.util.UUID

/** Where a page of the roles starts: after the role created at [createdAt] with [id], in the order of the list. */
public data class RolePosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of the roles, and whether more follow. */
public data class RolePage(
    val items: List<Role>,
    val hasMore: Boolean,
)

/**
 * The roles of the current tenant. The tables are tenant-scoped and read with plain SQL, so every statement names the
 * tenant of the scope itself. Writes join the active transaction.
 */
public interface RoleStore {
    public fun get(id: UUID): Role?

    /** The role whose name compares equal to [normalizedName]. */
    public fun findByName(normalizedName: String): Role?

    /** The built-in administrator role of the tenant, when it has been created. */
    public fun administrator(): Role?

    public fun list(
        limit: Int,
        after: RolePosition?,
        ascending: Boolean,
    ): RolePage

    public fun count(): Int

    /** A name another role of the tenant has is a unique violation of [NAME_CONSTRAINT]. */
    public fun add(role: Role)

    /** Saves [role] if its row still has [expectedVersion]; false when another change came first. */
    public fun update(
        role: Role,
        expectedVersion: String,
    ): Boolean

    public fun remove(id: UUID)

    public companion object {
        public const val NAME_CONSTRAINT: String = "uq_eolent_identity_role_name"
    }
}

/** The permissions granted to the roles of the current tenant. */
public interface RoleGrantStore {
    /** The permissions of each of [roleIds], sorted; a role without grants is absent. */
    public fun permissionsOf(roleIds: Collection<UUID>): Map<UUID, List<String>>

    public fun add(
        roleId: UUID,
        permission: String,
        at: Instant,
    )

    /** False when the role did not have the permission. */
    public fun remove(
        roleId: UUID,
        permission: String,
    ): Boolean

    public fun removeAll(roleId: UUID)
}

/**
 * Who holds which role. The checks of every request read it with the tenant named explicitly, so it does not depend on
 * the scope.
 */
public interface RoleAssignmentStore {
    /** How many principals hold [roleId] in the current tenant. */
    public fun countOf(roleId: UUID): Int

    /**
     * How many users of the current tenant whose status is in [statuses] hold [roleId]: the count the rule of the last
     * administrator needs.
     */
    public fun countHolders(
        roleId: UUID,
        statuses: Set<PrincipalStatus>,
    ): Int

    /** The ids of the users whose status is in [statuses] that hold [roleId] in the current tenant, ordered by id, at most [limit]. */
    public fun holderIds(
        roleId: UUID,
        statuses: Set<PrincipalStatus>,
        limit: Int,
    ): List<UUID>

    /** The ids of the roles each of [principalIds] holds in the current tenant, sorted. */
    public fun roleIdsOf(principalIds: Collection<UUID>): Map<UUID, List<UUID>>

    /** Gives [roleId] to [principalId] in the current tenant; false when it holds the role already. */
    public fun add(
        principalId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean

    /** Takes [roleId] from [principalId] in the current tenant, however it was given; false when it did not hold it. */
    public fun remove(
        principalId: UUID,
        roleId: UUID,
    ): Boolean

    /**
     * The permissions [principalId] holds through the roles it was given in [tenantId], the administrator role aside.
     * A disabled user holds none.
     */
    public fun permissionsOf(
        tenantId: UUID,
        principalId: UUID,
    ): Set<String>

    /** Whether [principalId] holds the administrator role of [tenantId] and is not disabled. */
    public fun isAdministrator(
        tenantId: UUID,
        principalId: UUID,
    ): Boolean

    /**
     * Whether [principalId] is a user of [tenantId] whose status is active: the holder of the built-in Everyone role. An
     * invited or disabled user, an agent (no user row) and an unknown id are not.
     */
    public fun isActiveUser(
        tenantId: UUID,
        principalId: UUID,
    ): Boolean
}

public class IdentityStores(
    public val roles: RoleStore,
    public val grants: RoleGrantStore,
    public val assignments: RoleAssignmentStore,
    public val principals: PrincipalStore,
    public val groupRoles: GroupRoleStore,
)

/**
 * The assignments a user holds from the groups of its tokens (hub `spec/permissions.md` section 2), next to those given
 * by hand, in the current tenant, and the record of the last token reconciled.
 */
public interface GroupRoleStore {
    /**
     * Records [groupRoles] as what the groups of a token issued at [issuedAt] (seconds) call for, for the user
     * [principalId], unless a token issued at the same time or later was recorded before; false then, and the older
     * token changes nothing.
     */
    public fun claim(
        principalId: UUID,
        groupRoles: String,
        issuedAt: Long,
    ): Boolean

    /**
     * What the groups of the last token reconciled called for, as [claim] recorded it; null before the first. Read with a
     * row lock held to the end of the transaction, so a parallel reconcile of the same principal waits and then reads
     * what this one recorded: the stored set and the assignments never fall out of step.
     */
    public fun reconciled(principalId: UUID): String?

    /** The roles [principalId] holds from groups. */
    public fun rolesOf(principalId: UUID): Set<UUID>

    /** How many users of the current tenant hold [roleId] from groups. */
    public fun countHolders(roleId: UUID): Int

    /**
     * Gives [roleId] to [principalId] from groups: a new assignment, or one given by hand that the groups now also call
     * for. True only for a new assignment; marking one held by hand changes nothing the principal holds.
     */
    public fun add(
        principalId: UUID,
        roleId: UUID,
        at: Instant,
    ): Boolean

    /**
     * Takes what the groups gave of [roleId] from [principalId]: the assignment goes unless it was also given by hand.
     * True when the principal no longer holds the role.
     */
    public fun remove(
        principalId: UUID,
        roleId: UUID,
    ): Boolean

    /**
     * Marks an assignment that came from groups as given by hand too, so the groups no longer take it; false when there
     * is none or it is given by hand already.
     */
    public fun markByHand(
        principalId: UUID,
        roleId: UUID,
    ): Boolean
}
