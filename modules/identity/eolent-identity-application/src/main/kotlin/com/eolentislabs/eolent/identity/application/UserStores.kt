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
)

/** The users of the current tenant. Writes join the transaction of the unit of work they run in. */
public interface PrincipalStore {
    public fun get(id: UUID): Principal?

    /** [email] is normalized ([Principal.normalizeEmail]). */
    public fun findByEmail(email: String): Principal?

    public fun list(
        limit: Int,
        after: PrincipalPosition?,
        ascending: Boolean,
        filter: PrincipalFilter,
    ): PrincipalPage

    public fun count(filter: PrincipalFilter): Int

    /** Adds a user; an address the tenant has is a unique violation of [EMAIL_CONSTRAINT]. */
    public fun add(principal: Principal)

    /** Saves the changed [principal] if its row still has [expectedVersion]; false when another change came first. */
    public fun update(
        principal: Principal,
        expectedVersion: String,
    ): Boolean

    public companion object {
        /** The unique constraint of the addresses of a tenant. */
        public const val EMAIL_CONSTRAINT: String = "uq_eolent_identity_principal_email"
    }
}
