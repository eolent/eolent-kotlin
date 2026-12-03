package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import java.time.Duration
import java.util.UUID

/** A host operator of the bootstrap or the seed, by the issuer and subject of its tokens. */
public data class HostOperatorEntry(
    val issuer: String,
    val subject: String,
    val displayName: String? = null,
)

/**
 * How host operators come to exist outside the API and how they sign in: the bootstrap of a new installation (its first
 * host administrators, exempt from the grantor's rule, hub ADR 0011 point (c)), the development seed, and the sign-in of
 * an operator's token, which names no tenant.
 */
public class HostAccess(
    private val stores: HostStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val roles: HostRoleService,
    private val catalog: PermissionCatalog,
    private val rules: UserRules,
    private val audit: HostAudit,
    private val lastSeenInterval: Duration = Duration.ofHours(1),
) {
    /**
     * Creates [operators] with the host administrator role, only while the deployment has no operator at all. Several
     * instances that start together: one commits, the others meet a unique constraint, which the caller tells apart
     * with [anyOperator].
     */
    public fun bootstrap(operators: Collection<HostOperatorEntry>) {
        if (operators.isEmpty() || stores.operators.count() > 0) return
        unitOfWork.run { outbox ->
            val admin = roles.ensureAdministratorRole(outbox)
            operators.forEach { entry ->
                val created = add(outbox, null, entry, listOf(admin.id))
                stores.assignments.add(created.id, admin.id, rules.now())
            }
        }
    }

    /** Whether the deployment has an operator. */
    public fun anyOperator(): Boolean = stores.operators.count() > 0

    /**
     * Makes the configuration of a development operator the truth: the operator [principalId] (created active, or
     * enabled again), holding the host administrator role when [administrator], otherwise its own role `seed:<id>`
     * with exactly [permissions] (a name the API refuses, so the seed never takes over a role somebody made). It runs at
     * every start: an operator the configuration lists is enabled again even when it was disabled meanwhile, so in a
     * shared development environment a restart undoes such a disable. The seed is exempt from the grantor's rule and
     * may name tenant permissions, which count only where the deployment lets host principals hold them.
     */
    public fun seed(
        principalId: UUID,
        entry: HostOperatorEntry,
        administrator: Boolean,
        permissions: Collection<String>,
    ) {
        permissions.forEach {
            require(
                PermissionName(it) in catalog,
            ) { "The host seed names \"$it\", which no installed module declares." }
        }
        unitOfWork.run { outbox ->
            val found = stores.operators.get(principalId) ?: add(outbox, principalId, entry, emptyList())
            check(found.issuer == entry.issuer.trim() && found.subject == entry.subject.trim()) {
                "The seeded host operator $principalId is registered with another issuer or subject than the configuration names."
            }
            if (found.status != PrincipalStatus.ACTIVE) {
                found.status = PrincipalStatus.ACTIVE
                found.updatedAt = rules.now()
                val expected = found.version
                found.version = UserRules.newVersion()
                check(stores.operators.update(found, expected)) { "The seeded operator $principalId changed while it was seeded." }
            }
            val admin = roles.ensureAdministratorRole(outbox)
            val own = seedRole(outbox, principalId, permissions)
            val (wanted, unwanted) = if (administrator) admin to own else own to admin
            stores.assignments.remove(found.id, unwanted.id)
            stores.assignments.add(found.id, wanted.id, rules.now())
        }
    }

    /** The operator of a token with no tenant claim: its id when it may sign in, the id alone when it is disabled. */
    public fun signIn(
        issuer: String,
        subject: String,
    ): SignInResult {
        val found = stores.operators.findBySubject(issuer, subject) ?: return SignInResult.REFUSED
        if (found.status == PrincipalStatus.DISABLED) return SignInResult(null, found.id)
        // Disabled by a parallel request while this one wrote: the stored row is the truth.
        if (!seen(found)) return SignInResult(null, found.id)
        return SignInResult(found.id)
    }

    // Writes the time of the sign-in at most once per interval; false when the operator turned out disabled meanwhile.
    private fun seen(found: HostOperator): Boolean {
        val now = rules.now()
        val last = found.lastSeenAt
        if (last != null && last.plus(lastSeenInterval).isAfter(now)) return true
        if (stores.operators.touch(found.id, now, now.minus(lastSeenInterval))) return true
        val status = stores.operators.get(found.id)?.status
        return status != null && status != PrincipalStatus.DISABLED
    }

    private fun add(
        outbox: Outbox,
        id: UUID?,
        entry: HostOperatorEntry,
        roleIds: List<UUID>,
    ): HostOperator {
        val now = rules.now()
        val created =
            HostOperator(
                id ?: ids.next(),
                entry.issuer.trim(),
                entry.subject.trim(),
                UserValidation.clean(entry.displayName),
                PrincipalStatus.ACTIVE,
                null,
                now,
                now,
                UserRules.newVersion(),
            )
        stores.operators.add(created)
        audit.record(outbox, HostAudit.OPERATOR, AuditKind.CREATE, created.id, null, audit.shown(created, roleIds))
        return created
    }

    private fun seedRole(
        outbox: Outbox,
        principalId: UUID,
        permissions: Collection<String>,
    ): HostRole {
        val name = "${Role.SEED_PREFIX}$principalId"
        val role =
            stores.roles.findByName(name) ?: run {
                val now = rules.now()
                HostRole(ids.next(), name, "The permissions of a development operator.", false, now, now, UserRules.newVersion())
                    .also(stores.roles::add)
                    .also { audit.record(outbox, HostAudit.ROLE, AuditKind.CREATE, it.id, null, audit.shown(it, emptyList())) }
            }
        val current =
            stores.grants
                .permissionsOf(listOf(role.id))[role.id]
                .orEmpty()
                .toSet()
        val wanted = permissions.toSet()
        (current - wanted).forEach { stores.grants.remove(role.id, it) }
        (wanted - current).forEach { stores.grants.add(role.id, it, rules.now()) }
        return role
    }
}
