package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import tools.jackson.databind.node.JsonNodeFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Host roles from the groups of a host operator's token (hub `spec/permissions.md` section 2): group name to host role
 * name, [GroupRoleSettings.ADMINISTRATOR] for the built-in host administrator role. Only the tokens of host operators
 * (no tenant claim) are reconciled here, so a tenant sign-in never gives a host role. Like [GroupRoles]: the newest token
 * wins, an assignment given by hand stays, and a removal applies to the last host administrator too, which is reported.
 */
public class HostGroupRoles(
    private val stores: HostStores,
    private val unitOfWork: UnitOfWork,
    private val rules: UserRules,
    private val audit: HostAudit,
    private val hostRoles: Map<String, String>,
    private val clock: Clock,
    private val memory: Duration = Duration.ofSeconds(DEFAULT_MEMORY_SECONDS),
) {
    private val log: System.Logger = System.getLogger(HostGroupRoles::class.java.name)

    private data class Remembered(
        val roles: String,
        val issuedAt: Long,
        val until: Instant,
    )

    private val reconciled = ConcurrentHashMap<UUID, Remembered>()

    /** Whether host roles from groups are on. */
    public val enabled: Boolean get() = hostRoles.isNotEmpty()

    /** Reconciles the operator [operatorId] with [groups], from a token issued at [issuedAt] (seconds). */
    public fun reconcile(
        operatorId: UUID,
        groups: Collection<String>,
        issuedAt: Long,
    ) {
        if (!enabled) return
        val wanted = groups.mapNotNull(hostRoles::get).distinct().sorted()
        val names = textOf(wanted)
        val now = clock.instant()
        // Only a token no newer than the one reconciled is answered here: a newer one always moves the stored iat on.
        val remembered = reconciled[operatorId]?.takeIf { it.until.isAfter(now) }
        if (remembered != null && remembered.roles == names && issuedAt <= remembered.issuedAt) return
        val claimed =
            unitOfWork.runRetryingConflicts { outbox ->
                // The roles the names resolve to now are recorded, so a host role created later is given with the next
                // newer token; a newer token that resolves to the roles recorded last only moves the claim on.
                val resolved = wanted.associateWith(::roleNamed)
                val roles = resolved.values.filterNotNull().sortedBy { it.id }
                val text = textOf(roles.map { it.id.toString() })
                // Read before the claim, with the row lock (select ... for update): a parallel reconcile of the same principal
                // waits here and then reads what this one recorded. Keep this order.
                val last = stores.groupRoles.reconciled(operatorId)
                stores.groupRoles.claim(operatorId, text, issuedAt) &&
                    (last == text || apply(outbox, operatorId, roles, groups, resolved.filterValues { it == null }.keys))
            }
        if (!claimed || memory.isZero) return
        if (reconciled.size >= MAX_ENTRIES) reconciled.clear()
        reconciled[operatorId] = Remembered(names, issuedAt, now + memory)
    }

    private fun textOf(values: Collection<String>): String =
        JsonNodeFactory.instance
            .arrayNode()
            .also { array -> values.forEach(array::add) }
            .toString()

    private fun apply(
        outbox: Outbox,
        operatorId: UUID,
        roles: List<HostRole>,
        groups: Collection<String>,
        missing: Set<String>,
    ): Boolean {
        missing.forEach { log.log(System.Logger.Level.WARNING, "A group maps to the host role \"$it\", which does not exist; skipped.") }
        val found = stores.operators.get(operatorId) ?: return true
        val target = roles.map { it.id }.toSet()
        val current = stores.groupRoles.rolesOf(operatorId)
        val added = target - current
        val removed = current - target
        if (added.isEmpty() && removed.isEmpty()) return true
        val before = roleIdsOf(found)
        val now = rules.now()
        // A role's version is touched with the change, so a delete of the role and this assignment take turns. A role
        // held by hand is only marked: nothing the operator holds changed.
        val given =
            roles.filter { it.id in added }.filter { role ->
                touch(role)
                stores.groupRoles.add(operatorId, role.id, now)
            }
        val taken = removed.filter { stores.groupRoles.remove(operatorId, it) }
        if (given.isEmpty() && taken.isEmpty()) return true
        save(found)
        audit.record(
            outbox,
            HostAudit.OPERATOR,
            AuditKind.UPDATE,
            found.id,
            audit.shown(found, before),
            audit.shown(found),
            mapOf(
                "x-component" to COMPONENT,
                "x-group" to
                    groups
                        .filter(hostRoles::containsKey)
                        .distinct()
                        .sorted()
                        .joinToString(","),
            ),
        )
        stores.roles
            .administrator()
            ?.takeIf { it.id in taken }
            ?.let(::reportIfNoAdministrator)
        return true
    }

    private fun roleNamed(name: String): HostRole? =
        if (name == GroupRoleSettings.ADMINISTRATOR) stores.roles.administrator() else stores.roles.findByName(Role.normalize(name))

    private fun reportIfNoAdministrator(admin: HostRole) {
        if (stores.assignments.countHolders(admin.id, activeOnly = true) > 0) return
        log.log(
            System.Logger.Level.WARNING,
            "A removal from a group left the deployment without an active host administrator. " +
                "Adding an operator to a group mapped to @administrator restores one.",
        )
    }

    private fun save(found: HostOperator) {
        val expected = found.version
        found.updatedAt = rules.now()
        found.version = UserRules.newVersion()
        if (!stores.operators.update(found, expected)) throw ConcurrencyConflictException()
    }

    private fun touch(role: HostRole) {
        val expected = role.version
        role.updatedAt = rules.now()
        role.version = UserRules.newVersion()
        if (!stores.roles.update(role, expected)) throw ConcurrencyConflictException()
    }

    private fun roleIdsOf(found: HostOperator): List<UUID> = stores.assignments.roleIdsOf(listOf(found.id))[found.id].orEmpty()

    private companion object {
        const val COMPONENT = "identity.group-roles"
        const val MAX_ENTRIES = 10_000
        const val DEFAULT_MEMORY_SECONDS = 30L
    }
}
