package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import java.time.Instant
import java.util.UUID

/** Where a page of users starts: after the user created at [createdAt] with [id], in the order of the list. */
public data class PrincipalPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of users, and whether more follow. */
public data class PrincipalPage(
    val items: List<Principal>,
    val hasMore: Boolean,
)

/** What a list of users asks for: [statuses] empty is every status; [text] matches address or display name, ignoring case. */
public data class PrincipalFilter(
    val statuses: Set<PrincipalStatus> = emptySet(),
    val text: String? = null,
    val awaitingMove: AwaitingMove? = null,
)

/**
 * Whether a user waits for a move to a new issuer: bound to [issuer], the former issuer in force, compared exactly.
 * [issuer] null: no rule is on, nobody waits. [waiting] true lists those who wait, false the others.
 */
public data class AwaitingMove(
    val issuer: String?,
    val waiting: Boolean,
)

/** The users of the current tenant. Writes join the transaction of the unit of work they run in. */
public interface PrincipalStore {
    public fun get(id: UUID): Principal?

    /** [email] is normalized ([Principal.normalizeEmail]). */
    public fun findByEmail(email: String): Principal?

    /** The user bound to the identity provider's [issuer] and [subject], compared exactly. */
    public fun findBySubject(
        issuer: String,
        subject: String,
    ): Principal?

    /**
     * Writes [at] as the time of the last sign-in of the user [id] unless it is disabled or its time is after [notBefore]
     * already; the version stays, as the time is advisory. False when nothing was written.
     */
    public fun touch(
        id: UUID,
        at: Instant,
        notBefore: Instant,
    ): Boolean

    public fun list(
        limit: Int,
        after: PrincipalPosition?,
        ascending: Boolean,
        filter: PrincipalFilter,
    ): PrincipalPage

    public fun count(filter: PrincipalFilter): Int

    /** Adds a user; an address the tenant has is a unique violation of [EMAIL_CONSTRAINT], a bound subject of [SUBJECT_CONSTRAINT]. */
    public fun add(principal: Principal)

    /**
     * Saves the changed [principal] (all but its id, tenant and creation) if its row still has [expectedVersion]; false
     * when another change came first.
     */
    public fun update(
        principal: Principal,
        expectedVersion: String,
    ): Boolean

    public companion object {
        /** The unique constraint of the addresses of a tenant. */
        public const val EMAIL_CONSTRAINT: String = "uq_eolent_identity_principal_email"

        /** The unique constraint of the identity provider's issuer and subject in a tenant. */
        public const val SUBJECT_CONSTRAINT: String = "uq_eolent_identity_principal_subject"
    }
}
