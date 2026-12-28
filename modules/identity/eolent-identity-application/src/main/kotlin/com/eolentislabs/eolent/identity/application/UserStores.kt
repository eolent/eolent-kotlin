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

/**
 * One person as the names-only lookup shows it (hub `spec/permissions.md` section 2, "Picking a person"): the id and the
 * display name, which is null for a user with no name and for a name that contains `@` (it counts as no name).
 */
public data class Person(
    val id: UUID,
    val displayName: String?,
)

/** Where a page of people starts: after the person with the masked [displayName] (null: no name) and [id]. */
public data class PersonPosition(
    val displayName: String?,
    val id: UUID,
)

/** A page of people, and whether more follow. */
public data class PersonPage(
    val items: List<Person>,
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

    /**
     * The active users of the current tenant, names only, in the one order every implementation returns: the masked display
     * name ascending (no name, or a name that contains `@`, after every named user) compared by Unicode code point, then the
     * id as lowercase canonical text. [query] matches a display name that has no `@`, ignoring case, anywhere in it; null or
     * empty matches everyone, and a user with no name only then.
     */
    public fun people(
        query: String?,
        limit: Int,
        after: PersonPosition?,
    ): PersonPage

    /** How many people [people] answers for [query] in all. */
    public fun countPeople(query: String?): Int

    /**
     * The principals among [ids] in the current tenant, ordered by id: with [activeUsersOnly] the active users (not agents),
     * otherwise whatever their kind or status.
     */
    public fun byIds(
        ids: Collection<UUID>,
        activeUsersOnly: Boolean,
    ): List<Principal>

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
