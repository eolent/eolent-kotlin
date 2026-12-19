package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.IdentityEvents
import com.eolentislabs.eolent.identity.contracts.UserEventData
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID

/**
 * Maps a person who signed in at the identity provider to a user of the current tenant (the caller establishes the
 * tenant the token names). In this order: the user bound to the issuer and subject, refused when disabled; otherwise an
 * invitation for the person's verified address, which is bound and becomes active; otherwise, when the settings allow it,
 * a new user with no role. An address the provider did not verify never binds an invitation, as anybody could otherwise
 * take an invitation by registering its address. The person's first requests may arrive together: a lost race on a
 * unique constraint or a version is repeated from a fresh read, where the winner is found by the first rule.
 */
public class SignInResolver(
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val rules: UserRules,
    private val settings: SignInSettings,
    private val limiter: AutoProvisionLimiter,
    /** Told after a user was moved to a new issuer and subject, so the caller can forget what it remembers of the user. */
    private val onMoved: (UUID) -> Unit = {},
    /** Where the reason of a refused sign-in is told (once per refused request, at info); see [SignInRefusal]. */
    private val logger: System.Logger = System.getLogger(SignInResolver::class.java.name),
) {
    /** Resolves [signIn]; see the type. */
    public fun resolve(signIn: SignIn): SignInResult {
        // The auto-provisioning budget is spent once per sign-in, not once per attempt.
        val budget = Budget()
        val result = resolveOnce(signIn, budget)
        // The caller answers every refusal alike; only this line says why.
        if (result.principalId == null) budget.refusal?.let { SignInRefusal.log(logger, it, signIn.issuer, TenantContext.currentTenantId) }
        return result
    }

    private fun resolveOnce(
        signIn: SignIn,
        budget: Budget,
    ): SignInResult {
        // Longer than the columns, or empty: no user could be bound to it.
        if (unusable(signIn)) return budget.refuse(SignInRefusal.Reason.SUBJECT_UNUSABLE)
        repeat(ATTEMPTS) {
            try {
                return attempt(signIn, budget).also { budget.moved?.let(onMoved) }
            } catch (lost: UniqueViolationException) {
                if (lost.constraintName !in RACES) throw lost
            } catch (_: ConcurrencyConflictException) {
                // Another request changed the user: the next attempt reads afresh.
            }
        }
        // Every attempt lost a race, so another request of the same person bound or created the user: the person is
        // the user found now, without a change of its own. Only a person nobody bound is refused.
        return winner(signIn, budget)
    }

    private fun winner(
        signIn: SignIn,
        budget: Budget,
    ): SignInResult {
        val user = stores.principals.findBySubject(signIn.issuer, signIn.subject) ?: return budget.refuse(SignInRefusal.Reason.NO_USER)
        return if (user.status ==
            PrincipalStatus.DISABLED
        ) {
            budget.refuseKnown(SignInRefusal.Reason.USER_DISABLED, user.id)
        } else {
            SignInResult(user.id)
        }
    }

    private class Budget {
        var spent: Boolean = false

        /** The user this sign-in moved, once the move is saved. */
        var moved: UUID? = null

        /** Why the last attempt refused the person, told in the log; a later attempt overwrites an earlier one. */
        var refusal: SignInRefusal.Refusal? = null

        /** Remembers why the person has no way in and answers so; [userId] only goes to the log. */
        fun refuse(
            reason: SignInRefusal.Reason,
            userId: UUID? = null,
        ): SignInResult {
            refusal = SignInRefusal.Refusal(reason, userId)
            return SignInResult.REFUSED
        }

        /** As [refuse] for the user that is disabled: the answer names it, so the caller can remember it (as before). */
        fun refuseKnown(
            reason: SignInRefusal.Reason,
            userId: UUID,
        ): SignInResult {
            refusal = SignInRefusal.Refusal(reason, userId)
            return SignInResult(null, userId)
        }
    }

    private fun attempt(
        signIn: SignIn,
        budget: Budget,
    ): SignInResult =
        unitOfWork.run { outbox ->
            val email =
                signIn.email
                    ?.let(Principal::normalizeEmail)
                    ?.takeIf { it.isNotEmpty() && PlaceholderAddress.fits(it) }
            val verified = email?.takeIf { signIn.emailVerified }
            val bound = stores.principals.findBySubject(signIn.issuer, signIn.subject)
            when {
                bound != null -> signedInAgain(outbox, bound, verified, budget)

                verified != null && stores.principals.findByEmail(verified) != null -> bind(outbox, verified, signIn, budget)

                settings.autoProvision -> provision(outbox, signIn, verified, budget)

                // Without a verified address no invitation can be found; with one, there is none and nobody is provisioned.
                verified == null -> budget.refuse(SignInRefusal.Reason.ADDRESS_NOT_VERIFIED)

                else -> budget.refuse(SignInRefusal.Reason.NO_USER)
            }
        }

    private fun signedInAgain(
        outbox: Outbox,
        user: Principal,
        verified: String?,
        budget: Budget,
    ): SignInResult {
        if (user.status == PrincipalStatus.DISABLED) return budget.refuseKnown(SignInRefusal.Reason.USER_DISABLED, user.id)
        val now = rules.now()
        if (verified != null && merge(outbox, user, verified)) return SignInResult(user.id)
        val last = user.lastSeenAt
        if (last == null || !last.plus(settings.lastSeenInterval).isAfter(now)) {
            // Only the time of the last sign-in changes. The person's parallel requests may write it together, and the one
            // that loses is no error; a user disabled meanwhile is: the stored row is the truth, not what this request read.
            if (!stores.principals.touch(user.id, now, now.minus(settings.lastSeenInterval)) &&
                stores.principals
                    .get(user.id)
                    ?.status
                    .let { it == null || it == PrincipalStatus.DISABLED }
            ) {
                return budget.refuseKnown(SignInRefusal.Reason.USER_DISABLED, user.id)
            }
        }
        return SignInResult(user.id)
    }

    private fun bind(
        outbox: Outbox,
        email: String,
        signIn: SignIn,
        budget: Budget,
    ): SignInResult {
        val invited = checkNotNull(stores.principals.findByEmail(email))
        // A parallel first request of the same person bound it between this request's two reads: it is this person's.
        if (invited.issuer == signIn.issuer && invited.subject == signIn.subject) return signedInAgain(outbox, invited, null, budget)
        // A user of the former issuer moves, when all five conditions of hub spec/tokens.md section 5b hold.
        if (mayMove(invited)) return move(outbox, invited, signIn, budget)
        if (invited.status != PrincipalStatus.INVITED || invited.subject != null) {
            // The address belongs to a person who is bound already (another account) or disabled: no second way in.
            val reason = SignInRefusal.whyNotMoved(invited, signIn, settings.formerIssuer, rules.now())
            return if (invited.status ==
                PrincipalStatus.DISABLED
            ) {
                budget.refuseKnown(reason, invited.id)
            } else {
                budget.refuse(reason, invited.id)
            }
        }
        val before = rules.shown(invited)
        invited.issuer = signIn.issuer
        invited.subject = signIn.subject
        invited.status = PrincipalStatus.ACTIVE
        invited.displayName = invited.displayName ?: clean(signIn.displayName)
        invited.lastSeenAt = rules.now()
        rules.save(invited)
        outbox.publish(IdentityEvents.USER_ACTIVATED, UserEventData(invited.id), invited.id.toString())
        rules.record(outbox, AuditKind.UPDATE, invited, before)
        return SignInResult(invited.id)
    }

    // Conditions 3, 4 and 5 (1 and 2 hold where this is called: nobody is bound to the pair, and [user] has the verified address):
    // active, bound to exactly the former issuer, before the end date, and an administrator only when listed.
    private fun mayMove(user: Principal): Boolean {
        val former = settings.formerIssuer?.takeIf { it.isOn(rules.now()) } ?: return false
        if (user.status != PrincipalStatus.ACTIVE || user.issuer != former.issuer || user.subject == null) return false
        return !holdsAdministratorRole(user) || user.email in former.administrators
    }

    private fun holdsAdministratorRole(user: Principal): Boolean {
        val admin = stores.roles.administrator() ?: return false
        return admin.id in stores.assignments.roleIdsOf(listOf(user.id))[user.id].orEmpty()
    }

    // Moving keeps the id, status, roles and name; a version lost to a parallel first request is repeated, and finds the pair.
    private fun move(
        outbox: Outbox,
        user: Principal,
        signIn: SignIn,
        budget: Budget,
    ): SignInResult {
        val before = rules.shown(user, binding = true)
        user.issuer = signIn.issuer
        user.subject = signIn.subject
        user.lastSeenAt = rules.now()
        rules.save(user)
        outbox.publish(IdentityEvents.USER_MOVED, UserEventData(user.id), user.id.toString())
        rules.record(outbox, AuditKind.UPDATE, user, before, binding = true)
        budget.moved = user.id
        return SignInResult(user.id)
    }

    private fun provision(
        outbox: Outbox,
        signIn: SignIn,
        verified: String?,
        budget: Budget,
    ): SignInResult {
        // Only a verified address is a real one: an unverified one would take the address from the person it belongs to,
        // so such a person, like one with no address, gets a placeholder. A verified address somebody else holds was
        // handled as an invitation; any other holder of the address means no way in.
        val address = verified ?: PlaceholderAddress.of(signIn.issuer, signIn.subject)
        stores.principals.findByEmail(address)?.let { holder ->
            // A parallel first request of the same person created it between this request's two reads.
            val ours = holder.issuer == signIn.issuer && holder.subject == signIn.subject
            return if (ours) signedInAgain(outbox, holder, null, budget) else budget.refuse(SignInRefusal.Reason.ADDRESS_TAKEN, holder.id)
        }
        // The budget is spent where a user is about to be created, not on a sign-in refused for its address.
        // Over the limit the person is not refused as unknown: the sign-in is answered `429 Eolent.RateLimited`, to try later.
        if (!budget.spent && !limiter.tryAcquire(TenantContext.requireTenantId())) {
            throw PlatformException(PlatformErrors.RATE_LIMITED, "Too many new users of the tenant sign in at once; try again in a minute.")
        }
        budget.spent = true
        val now = rules.now()
        val user =
            Principal(
                ids.next(),
                TenantContext.requireTenantId(),
                address,
                clean(signIn.displayName),
                PrincipalStatus.ACTIVE,
                Principal.SOURCE_AUTO_PROVISIONED,
                signIn.issuer,
                signIn.subject,
                now,
                now,
                now,
                UserRules.newVersion(),
            )
        stores.principals.add(user)
        outbox.publish(IdentityEvents.USER_ACTIVATED, UserEventData(user.id), user.id.toString())
        rules.record(outbox, AuditKind.CREATE, user, null, emptyList())
        return SignInResult(user.id)
    }

    // The person was auto-provisioned while an administrator's invitation for the same address, now verified, was waiting:
    // the invitation's roles go to the user and the invitation is retired (disabled, giving its address up; another module
    // may hold its id), so nothing an administrator decided is lost. The invitation is written first, as two rows may not
    // hold the address at once. Returns whether anything changed.
    private fun merge(
        outbox: Outbox,
        user: Principal,
        email: String,
    ): Boolean {
        if (user.source != Principal.SOURCE_AUTO_PROVISIONED || email == user.email) return false
        val invited = stores.principals.findByEmail(email) ?: return false
        if (invited.id == user.id || invited.status != PrincipalStatus.INVITED || invited.subject != null) return false
        val held =
            stores.assignments
                .roleIdsOf(listOf(user.id))[user.id]
                .orEmpty()
                .toMutableSet()
        val moved = stores.assignments.roleIdsOf(listOf(invited.id))[invited.id].orEmpty()
        val now = rules.now()
        val invitedBefore = rules.shown(invited)
        moved.forEach { roleId ->
            stores.assignments.remove(invited.id, roleId)
            rules.unassigned(outbox, invited, roleId)
        }
        invited.status = PrincipalStatus.DISABLED
        invited.email = PlaceholderAddress.merged(invited.id)
        rules.save(invited)
        outbox.publish(IdentityEvents.USER_DISABLED, UserEventData(invited.id), invited.id.toString())
        rules.record(outbox, AuditKind.UPDATE, invited, invitedBefore, emptyList())
        val userBefore = rules.shown(user)
        moved.filter(held::add).forEach { roleId ->
            stores.assignments.add(user.id, roleId, now)
            rules.assigned(outbox, user, roleId)
        }
        user.email = email
        user.source = Principal.SOURCE_INVITED
        user.lastSeenAt = now
        rules.save(user)
        outbox.publish(IdentityEvents.USER_ACTIVATED, UserEventData(user.id), user.id.toString())
        rules.record(outbox, AuditKind.UPDATE, user, userBefore)
        return true
    }

    private companion object {
        fun clean(name: String?): String? = name?.trim()?.takeIf { it.isNotEmpty() }?.take(Principal.DISPLAY_NAME_LENGTH)

        fun unusable(signIn: SignIn): Boolean =
            signIn.issuer.isEmpty() || signIn.subject.isEmpty() ||
                signIn.issuer.length > Principal.ISSUER_LENGTH || signIn.subject.length > Principal.SUBJECT_LENGTH

        const val ATTEMPTS = 3
        val RACES = setOf(PrincipalStore.EMAIL_CONSTRAINT, PrincipalStore.SUBJECT_CONSTRAINT)
    }
}
