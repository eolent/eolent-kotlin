package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.IdentityEvents
import com.eolentislabs.eolent.identity.contracts.UserEventData
import com.eolentislabs.eolent.identity.contracts.UserSignInResetEventData
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.access.GivenPermission
import com.eolentislabs.eolent.kernel.access.GrantRule
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/** The request to invite a user. */
public data class InviteUser(
    val email: String?,
    val displayName: String? = null,
    val roleIds: List<UUID>? = null,
)

/**
 * The changes of the users of the current tenant (hub `spec/permissions.md` section 2): each validates, changes and
 * commits through the [UnitOfWork], with its event and its audit entry. Giving roles follows hub ADR 0011: a caller gives
 * only roles whose every permission it holds ([held], its effective permissions in the tenant).
 */
public class UserService(
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val rules: UserRules,
    private val cache: PrincipalCache? = null,
    /** Grants come from an external source (hub ADR 0016): an invitation that names roles is refused with `409`. */
    private val rolesManagedExternally: Boolean = false,
) {
    /**
     * Invites a user: an `invited` user with the address, holding the roles named. The roles' permissions are checked
     * against the caller before an unknown role id is reported, so the refusal does not depend on an unknown id named
     * beside a role the caller may not give.
     */
    public fun invite(
        request: InviteUser,
        held: Set<PermissionName>,
    ): Principal {
        UserValidation.invite(request)
        requireRolesHere(request)
        val email = Principal.normalizeEmail(checkNotNull(request.email))
        return emailDecides(email) {
            unitOfWork.run { outbox ->
                if (stores.principals.findByEmail(email) != null) throw rules.emailTaken(email)
                val named = request.roleIds.orEmpty()
                val found = named.distinct().associateWith(stores.roles::get)
                val roles = found.values.filterNotNull()
                rules.requireHeld(held, roles)
                val unknown =
                    named.indices.filter { found[named[it]] == null }.map {
                        ValidationItem(PlatformErrors.Items.UNKNOWN_VALUE, ProblemLocation.Pointer("/roleIds/$it"))
                    }
                if (unknown.isNotEmpty()) throw ValidationException(unknown)
                val now = rules.now()
                val principal =
                    Principal(
                        ids.next(),
                        TenantContext.requireTenantId(),
                        email,
                        UserValidation.clean(request.displayName),
                        PrincipalStatus.INVITED,
                        Principal.SOURCE_INVITED,
                        null,
                        null,
                        null,
                        now,
                        now,
                        UserRules.newVersion(),
                    )
                stores.principals.add(principal)
                roles.forEach { stores.assignments.add(principal.id, it.id, now) }
                outbox.publish(IdentityEvents.USER_INVITED, UserEventData(principal.id), principal.id.toString())
                roles.forEach { rules.assigned(outbox, principal, it.id) }
                rules.record(outbox, AuditKind.CREATE, principal, null, roles.map { it.id }.sorted())
                principal
            }
        }
    }

    /** Changes a user's display name (null leaves it, the empty text clears it); [precondition] checks the loaded user first. */
    public fun update(
        id: UUID,
        displayName: String?,
        precondition: (Principal) -> Unit = {},
    ): Principal =
        unitOfWork.runRetryingConflicts { outbox ->
            val user = stores.principals.get(id) ?: throw NotFoundException()
            precondition(user)
            UserValidation.displayName(displayName)
            val name = UserValidation.clean(displayName)
            if (displayName != null && name != user.displayName) {
                val before = rules.shown(user)
                user.displayName = name
                rules.save(user)
                rules.record(outbox, AuditKind.UPDATE, user, before)
            }
            user
        }

    /**
     * Disables a user: it holds no permission any more. The last administrator who can act is not disabled. Disabling a
     * disabled user changes nothing. The check and the change are one serializable transaction, so two requests that
     * disable two different administrators cannot both pass it. Disabling an administrator needs a caller who holds every
     * tenant permission ([held]), checked first, also when nothing changes. Its sign-in is refused from then on: at once
     * on this instance, and on the others once they forget what they remembered of it.
     */
    public fun disable(
        id: UUID,
        held: Set<PermissionName>,
    ): Principal =
        rules
            .serializable(unitOfWork) { outbox ->
                val user = stores.principals.get(id) ?: throw NotFoundException()
                rules.requireMayChangeAdministrator(held, user)
                if (user.status != PrincipalStatus.DISABLED) {
                    rules.ensureAnotherAdministrator(user)
                    setStatus(outbox, user, PrincipalStatus.DISABLED, IdentityEvents.USER_DISABLED)
                }
                user
            }.also { cache?.invalidate(it.id) }

    /**
     * Enables a disabled user again: active when it has signed in before, invited otherwise. Enabling an administrator
     * gives back what the administrator role holds, so it needs what disabling one needs.
     */
    public fun enable(
        id: UUID,
        held: Set<PermissionName>,
    ): Principal =
        unitOfWork
            .runRetryingConflicts { outbox ->
                val user = stores.principals.get(id) ?: throw NotFoundException()
                rules.requireMayChangeAdministrator(held, user)
                if (user.status == PrincipalStatus.DISABLED) {
                    val status = if (user.subject == null) PrincipalStatus.INVITED else PrincipalStatus.ACTIVE
                    setStatus(outbox, user, status, IdentityEvents.USER_ENABLED)
                }
                user
            }.also { cache?.invalidate(it.id) }

    /**
     * Resets one person's sign-in (hub ADR 0037, `spec/permissions.md` section 2): the user loses issuer and subject, gets
     * [email] when one is given, and is invited again with the same id and roles; the person accepts by verified address.
     * Guarded like a grant, in this order: the caller ([held], and [alsoHeld]: what the user holds beyond the roles the
     * module keeps, for grants from an external source) holds every permission of the user's roles
     * (`403 Eolent.PermissionNotHeld`); a new address (one that differs from the user's current one) needs
     * [NEW_ADDRESS] (the same `403`, with an item at `/email`; the tenant administrator holds it as every tenant
     * permission, an agent only when it was granted it); then `409` for oneself ([callerId]), for a disabled user, for
     * the last active administrator and for an address another user has. One serializable transaction, so two resets
     * cannot both pass the last-administrator check.
     */
    public fun resetSignIn(
        id: UUID,
        email: String?,
        callerId: UUID?,
        held: Set<PermissionName>,
        alsoHeld: Set<PermissionName> = emptySet(),
    ): Principal {
        if (email != null) UserValidation.invite(InviteUser(email))
        val address = email?.let(Principal::normalizeEmail)
        return emailDecides(address.orEmpty()) {
            rules
                .serializable(unitOfWork) { outbox ->
                    val user = stores.principals.get(id) ?: throw NotFoundException()
                    val roleIds = stores.assignments.roleIdsOf(listOf(user.id))[user.id].orEmpty()
                    rules.requireHeld(held, roleIds.mapNotNull(stores.roles::get))
                    GrantRule.requireHeld(held, alsoHeld.map { GivenPermission(it) })
                    val target = address?.takeIf { it != user.email }
                    val changes = target != null
                    if (changes) GrantRule.requireHeld(held, listOf(GivenPermission(NEW_ADDRESS, ProblemLocation.Pointer("/email"))))
                    requireResettable(user, callerId)
                    if (user.status == PrincipalStatus.ACTIVE) rules.ensureAnotherAdministrator(user)
                    if (target != null && stores.principals.findByEmail(target) != null) throw rules.emailTaken(target)
                    val before = rules.shown(user, binding = true)
                    user.issuer = null
                    user.subject = null
                    user.status = PrincipalStatus.INVITED
                    if (target != null) user.email = target
                    rules.save(user)
                    outbox.publish(
                        IdentityEvents.USER_SIGN_IN_RESET,
                        UserSignInResetEventData(user.id, changes),
                        user.id.toString(),
                    )
                    rules.record(outbox, AuditKind.UPDATE, user, before, binding = true)
                    user
                }.also { cache?.invalidate(it.id) }
        }
    }

    // Not oneself, and not a disabled user, whose sign-in is refused anyway: enable first.
    private fun requireResettable(
        user: Principal,
        callerId: UUID?,
    ) {
        if (callerId == user.id) throw ModuleException(RESET_SELF, "A user does not reset their own sign-in.")
        if (user.status == PrincipalStatus.DISABLED) throw ModuleException(RESET_DISABLED, "Enable the user first.")
    }

    // Where grants come from an external source, an invitation that names roles would give data that decides nothing.
    private fun requireRolesHere(request: InviteUser) {
        if (rolesManagedExternally && !request.roleIds.isNullOrEmpty()) {
            throw PlatformException(PlatformErrors.EXTERNALLY_MANAGED, "Roles are managed by the external source of grants.")
        }
    }

    private fun setStatus(
        outbox: com.eolentislabs.eolent.kernel.outbox.Outbox,
        user: Principal,
        status: PrincipalStatus,
        event: String,
    ) {
        val before = rules.shown(user)
        user.status = status
        rules.save(user)
        outbox.publish(event, UserEventData(user.id), user.id.toString())
        rules.record(outbox, AuditKind.UPDATE, user, before)
    }

    // A unique index that decided a race is the same conflict the check reports.
    private fun <T> emailDecides(
        email: String,
        work: () -> T,
    ): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == PrincipalStore.EMAIL_CONSTRAINT) throw rules.emailTaken(email)
            throw violation
        }

    public companion object {
        /** The permission to give a new address when resetting a sign-in (hub `spec/permissions.md` section 2); no parent. */
        public val NEW_ADDRESS: PermissionName = PermissionName("Identity.Users.ResetSignIn.NewAddress")

        /** An address another user of the tenant has. */
        public val EMAIL_TAKEN: ErrorType = ErrorType(ErrorCode.module("Identity", "Users", "EmailTaken"), 409)

        /** The change would leave the tenant without an administrator who can act. */
        public val LAST_ADMINISTRATOR: ErrorType = ErrorType(ErrorCode.module("Identity", "Roles", "LastAdministrator"), 409)

        /** A user cannot reset their own sign-in. */
        public val RESET_SELF: ErrorType = ErrorType(ErrorCode.module("Identity", "Users", "ResetSelf"), 409)

        /** A disabled user's sign-in is not reset: enable the user first. */
        public val RESET_DISABLED: ErrorType = ErrorType(ErrorCode.module("Identity", "Users", "ResetDisabled"), 409)

        internal fun lastAdministrator() = ModuleException(LAST_ADMINISTRATOR)
    }
}

/** Whether [email] is an address an invitation accepts. */
public fun isInvitableAddress(email: String): Boolean = runCatching { UserValidation.invite(InviteUser(email)) }.isSuccess

/** The checks of the user requests that need no data; every violation is reported at once. */
internal object UserValidation {
    // An address: something, one @, a host with a dot; no spaces. The identity provider verifies it for real.
    private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    private const val MAX_ROLES = 50

    fun invite(request: InviteUser) {
        val items = mutableListOf<ValidationItem>()
        val email = request.email?.trim()
        when {
            email.isNullOrEmpty() -> items += item(PlatformErrors.Items.REQUIRED, "/email")
            email.length > Principal.EMAIL_LENGTH -> items += item(PlatformErrors.Items.TOO_LONG, "/email")
            !EMAIL.matches(email) -> items += item(PlatformErrors.Items.INVALID, "/email")
        }
        if ((request.displayName?.trim()?.length ?: 0) >
            Principal.DISPLAY_NAME_LENGTH
        ) {
            items += item(PlatformErrors.Items.TOO_LONG, "/displayName")
        }
        if ((request.roleIds?.size ?: 0) > MAX_ROLES) items += item(PlatformErrors.Items.INVALID, "/roleIds")
        if (items.isNotEmpty()) throw ValidationException(items)
    }

    fun displayName(name: String?) {
        if ((name?.trim()?.length ?: 0) > Principal.DISPLAY_NAME_LENGTH) {
            throw ValidationException(listOf(item(PlatformErrors.Items.TOO_LONG, "/displayName")))
        }
    }

    fun clean(text: String?): String? = text?.trim()?.takeIf { it.isNotEmpty() }

    private fun item(
        code: ErrorCode,
        pointer: String,
    ) = ValidationItem(code, ProblemLocation.Pointer(pointer))
}
