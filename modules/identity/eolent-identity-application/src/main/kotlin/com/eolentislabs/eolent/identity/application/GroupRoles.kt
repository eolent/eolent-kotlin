package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Which tenant role each group of a token calls for (hub `spec/permissions.md` section 2, assignments from groups):
 * group name to role name, [ADMINISTRATOR] for the tenant's built-in administrator role. One list for the deployment;
 * the tenant is the token's.
 */
public data class GroupRoleSettings(
    val tenantRoles: Map<String, String> = emptyMap(),
) {
    /** Whether assignments from groups are on. */
    val enabled: Boolean get() = tenantRoles.isNotEmpty()

    /** The role names [groups] call for, sorted and without duplicates. */
    public fun rolesFor(groups: Collection<String>): List<String> = groups.mapNotNull(tenantRoles::get).distinct().sorted()

    public companion object {
        /** The mapping value that names the tenant's built-in administrator role. */
        public const val ADMINISTRATOR: String = "@administrator"
    }
}

/**
 * Reconciles a user's assignments from groups with the groups of a token, in the current tenant: gives the roles the
 * groups call for and takes those whose group is gone. Only assignments from groups change; one given by hand stays.
 * A token issued at the same time as, or before, the last one reconciled changes nothing (newest token wins), and so does
 * a newer one whose groups call for the roles reconciled last: an administrator's change by hand stays until the groups
 * change (hub `spec/permissions.md` section 2, reconciled whenever the mapped groups differ). A removal
 * applies even to the tenant's last administrator, which is then reported. Each change is audited with a `system`
 * actor: the person did not ask for it.
 */
public class GroupRoles(
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val rules: UserRules,
    private val settings: GroupRoleSettings,
    private val clock: Clock,
    /** How long this instance trusts what it reconciled last, before it asks the database again (at most 60 seconds). */
    private val memory: Duration = Duration.ofSeconds(DEFAULT_MEMORY_SECONDS),
) {
    private val log: System.Logger = System.getLogger(GroupRoles::class.java.name)

    private data class Remembered(
        val roles: String,
        val issuedAt: Long,
        val until: Instant,
    )

    // What this instance reconciled last per tenant and user, for a short time: a token issued no later than the one
    // reconciled, whose groups call for the same roles, is answered here, without the database. A newer token always
    // reaches the claim, so the stored iat moves on and an older token arriving later cannot change anything. Another
    // instance may reconcile a newer token meanwhile; the database decides then.
    private val reconciled = ConcurrentHashMap<Pair<UUID, UUID>, Remembered>()

    /** Whether assignments from groups are on. */
    public val enabled: Boolean get() = settings.enabled

    /** Reconciles the user [userId] of the current tenant with [groups], from a token issued at [issuedAt] (seconds). */
    public fun reconcile(
        userId: UUID,
        groups: Collection<String>,
        issuedAt: Long,
    ) {
        if (!settings.enabled) return
        val wanted = settings.rolesFor(groups)
        val names = textOf(wanted)
        val key = TenantContext.requireTenantId() to userId
        val now = clock.instant()
        val remembered = reconciled[key]?.takeIf { it.until.isAfter(now) }
        if (remembered != null && remembered.roles == names && issuedAt <= remembered.issuedAt) return
        val claimed =
            unitOfWork.runRetryingConflicts { outbox ->
                // A disabled user is never reconciled (the development issuers pass without the status check).
                val user = stores.principals.get(userId)
                if (user == null || user.status == PrincipalStatus.DISABLED) return@runRetryingConflicts false
                // What is recorded is the roles the names resolve to now, so a mapped role created or renamed later is
                // given with the next newer token, even when the groups stay the same.
                val resolved = wanted.associateWith(::roleNamed)
                val target =
                    resolved.values
                        .filterNotNull()
                        .map { it.id }
                        .toSortedSet()
                val text = textOf(target.map(UUID::toString))
                // Read before the claim, with the row lock (select ... for update): a parallel reconcile of the same principal
                // waits here and then reads what this one recorded. Keep this order.
                val last = stores.groupRoles.reconciled(userId)
                // The claim decides the order of tokens: an older one stops here and changes nothing. A newer one that
                // resolves to the roles recorded last only moves the claim on.
                stores.groupRoles.claim(userId, text, issuedAt) &&
                    (last == text || apply(outbox, user, target, groups, resolved.filterValues { it == null }.keys))
            }
        if (!claimed || memory.isZero) return
        if (reconciled.size >= MAX_ENTRIES) reconciled.clear()
        reconciled[key] = Remembered(names, issuedAt, now + memory)
    }

    private fun textOf(values: Collection<String>): String =
        JsonNodeFactory.instance
            .arrayNode()
            .also { array -> values.forEach(array::add) }
            .toString()

    // Gives and takes what the groups call for; true once the claim is recorded, whether or not anything changed.
    private fun apply(
        outbox: Outbox,
        user: Principal,
        target: Set<UUID>,
        groups: Collection<String>,
        missing: Set<String>,
    ): Boolean {
        missing.forEach { name ->
            log.log(
                System.Logger.Level.WARNING,
                "A group maps to the role \"$name\", which the tenant ${TenantContext.requireTenantId()} does not have; skipped.",
            )
        }
        val current = stores.groupRoles.rolesOf(user.id)
        val added = target - current
        val removed = current - target
        if (added.isEmpty() && removed.isEmpty()) return true
        val before = rules.shown(user)
        val now = rules.now()
        // A role the user already holds by hand is only marked: no event, as nothing the user holds changed.
        val given = added.filter { roleId -> stores.groupRoles.add(user.id, roleId, now) }
        val taken = removed.filter { roleId -> stores.groupRoles.remove(user.id, roleId) }
        if (given.isEmpty() && taken.isEmpty()) return true
        given.forEach { roleId -> rules.assigned(outbox, user, roleId) }
        taken.forEach { roleId -> rules.unassigned(outbox, user, roleId) }
        rules.save(user)
        rules.record(outbox, AuditKind.UPDATE, user, before, actorExtensions = mapOf(COMPONENT to NAME, GROUP to groupsOf(groups)))
        stores.roles
            .administrator()
            ?.takeIf { it.id in taken }
            ?.let(::reportIfNoAdministrator)
        return true
    }

    private fun roleNamed(name: String): Role? =
        if (name == GroupRoleSettings.ADMINISTRATOR) stores.roles.administrator() else stores.roles.findByName(Role.normalize(name))

    // The tenant keeps an administrator who can act, unless a group removal took the last one: that is reported.
    private fun reportIfNoAdministrator(admin: Role) {
        if (stores.assignments.countHolders(admin.id, setOf(PrincipalStatus.ACTIVE)) > 0) return
        log.log(
            System.Logger.Level.WARNING,
            "A removal from a group left the tenant ${TenantContext.requireTenantId()} without an active administrator. " +
                "A host operator can invite one (identityTenantAdministratorsInvite).",
        )
    }

    private fun groupsOf(groups: Collection<String>): String =
        groups
            .filter(settings.tenantRoles::containsKey)
            .distinct()
            .sorted()
            .joinToString(",")
            .take(MAX_GROUP_TEXT)

    private companion object {
        const val COMPONENT = "x-component"
        const val GROUP = "x-group"
        const val NAME = "identity.group-roles"
        const val MAX_ENTRIES = 10_000
        const val MAX_GROUP_TEXT = 1000
        const val DEFAULT_MEMORY_SECONDS = 30L
    }
}
