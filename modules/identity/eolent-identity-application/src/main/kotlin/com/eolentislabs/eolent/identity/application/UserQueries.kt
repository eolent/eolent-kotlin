package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorHandover
import com.eolentislabs.eolent.tenants.contracts.TenantEvents
import com.eolentislabs.eolent.tenants.contracts.TenantLookup
import java.util.UUID

/** The reads of the users of the current tenant. They go to the stores directly. */
public class UserQueries(
    private val stores: IdentityStores,
    /** The rule for a change of identity provider, for `awaitingMove`; null: off. */
    private val formerIssuer: FormerIssuer? = null,
    private val clock: java.time.Clock = java.time.Clock.systemUTC(),
) {
    /** The former issuer while the rule is on (before its end date), or null: users bound to it await a move. */
    public fun awaitingIssuer(): String? = formerIssuer?.takeIf { it.isOn(clock.instant()) }?.issuer

    /** One user; `404` when the tenant has none with [id]. */
    public fun get(id: UUID): Principal = stores.principals.get(id) ?: throw NotFoundException()

    public fun list(
        limit: Int,
        after: PrincipalPosition?,
        ascending: Boolean,
        filter: PrincipalFilter,
    ): PrincipalPage = stores.principals.list(limit, after, ascending, filter)

    public fun count(filter: PrincipalFilter): Int = stores.principals.count(filter)

    /** The names-only lookup of the active people of the tenant (hub `spec/permissions.md` section 2, "Picking a person"). */
    public fun people(
        query: String?,
        limit: Int,
        after: PersonPosition?,
    ): PersonPage = stores.principals.people(query, limit, after)

    public fun countPeople(query: String?): Int = stores.principals.countPeople(query)

    /** The ids of the roles each user holds, sorted. */
    public fun roleIdsOf(users: Collection<Principal>): Map<UUID, List<UUID>> = stores.assignments.roleIdsOf(users.map { it.id })
}

/**
 * Gives every new tenant its administrator role, and its first administrator when the tenants module holds an address
 * for it ([TenantAdministratorHandover]), in one unit of work within the new tenant: the handover is completed with the
 * invitation, or neither happens. Idempotent, as a delivery may repeat: a redelivery finds the address gone.
 */
public class TenantCreatedSubscriber(
    private val roles: RoleService,
    private val assignments: RoleAssignments,
    /** Null without the tenants module, whose event then never comes. */
    private val handover: TenantAdministratorHandover?,
    private val unitOfWork: UnitOfWork,
) : EventSubscriber {
    override val eventTypes: Set<String> = setOf(TenantEvents.CREATED)

    override fun handle(envelope: EventEnvelope) {
        val tenantId = UUID.fromString(checkNotNull(envelope.data.get("tenantId")?.stringValue()) { "The event names no tenant." })
        val hasAdministrator = envelope.data.get("hasAdministrator")?.booleanValue() ?: false
        // The event of a tenant belongs to no tenant: the work names the new one itself.
        TenantContext.inTenant(tenantId) {
            unitOfWork.run { outbox ->
                roles.ensureAdministratorRole(outbox)
                if (hasAdministrator) {
                    handover?.find(tenantId)?.let { email ->
                        assignments.stageAdministrator(email, outbox)
                        handover.complete(tenantId)
                    }
                }
            }
        }
    }
}

/**
 * The one act of a host operator that writes tenant data (hub ADR 0011): inviting the administrator of a tenant that
 * has none, or another one. The tenant must exist; the tenant is established for exactly this write, and it is recorded
 * as an action entry of the tenant's log, committed with the invitation. Two invitations of one address that arrive
 * together both succeed: the one that loses the race on the address is repeated and finds the user the other created.
 */
public class TenantAdministratorInvitations(
    /** Null without the tenants module: there is no tenant to invite into. */
    private val tenants: TenantLookup?,
    private val assignments: RoleAssignments,
    private val unitOfWork: UnitOfWork,
    private val audit: AuditTrail? = null,
) {
    public fun invite(
        tenantId: UUID,
        email: String?,
    ) {
        UserValidation.invite(InviteUser(email))
        if (tenants?.get(tenantId) == null) throw NotFoundException()
        // The host operator acts in the tenant for exactly this write, as itself: it stays the actor of the entry.
        // This operation is the one exception to the switch permission (its own host permission guards it).
        val address = checkNotNull(email)
        TenantContext.run(tenantId, TenantContext.currentCaller) {
            try {
                stage(address)
            } catch (lost: UniqueViolationException) {
                if (lost.constraintName != PrincipalStore.EMAIL_CONSTRAINT) throw lost
                stage(address)
            }
        }
    }

    private fun stage(email: String) {
        unitOfWork.runRetryingConflicts { outbox ->
            assignments.stageAdministrator(email, outbox)
            audit?.recordAction(outbox, UserRules.MODULE, UserRules.ENTITY, null, "invite-administrator")
        }
    }
}
