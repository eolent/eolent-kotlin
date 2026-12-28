package com.eolentislabs.eolent.identity.contracts

import java.util.UUID

/**
 * How to reach a principal of the current tenant: what a module needs to send it a message.
 *
 * [email] is personal data: pass it to the mail module and never log it. It is null when the person has no real address
 * (one that sign-in made up for a person without a verified address ends in `.invalid` and is not given out).
 * [toString] names nothing of the person.
 */
public class PrincipalContact(
    public val id: UUID,
    /** The address, lower case, or null. */
    public val email: String?,
    public val displayName: String?,
) {
    override fun toString(): String = "PrincipalContact"

    override fun equals(other: Any?): Boolean =
        other is PrincipalContact && id == other.id && email == other.email && displayName == other.displayName

    override fun hashCode(): Int = listOf(id, email, displayName).hashCode()
}

/**
 * The questions about who holds a role and how to reach a person, for modules that route work to people (approvals). It
 * answers for the current tenant only, and only about active users: an invited or disabled user holds nothing here, and
 * an agent is not a person. Another module uses this, never the identity module's tables (hub ADR 0009, rule 2).
 */
public interface PrincipalDirectory {
    /**
     * The ids of the active users that hold the role named [roleName] (compared without regard to case), at most
     * [MAX_HOLDERS], ordered by id; empty when the tenant has no such role.
     */
    public fun roleHolderIds(roleName: String): List<UUID>

    /**
     * The contacts of the active users with these [ids]; an unknown, invited, disabled or agent id is left out. Any number
     * of ids is accepted (one query per [MAX_ITEMS] ids, so keep the list to the people you need); the answer is ordered by id.
     */
    public fun contacts(ids: Collection<UUID>): List<PrincipalContact>

    public companion object {
        /** The most principals [roleHolderIds] returns. */
        public const val MAX_HOLDERS: Int = 1000

        /** How many ids [contacts] looks up in one query. */
        public const val MAX_ITEMS: Int = 200
    }
}

/** What another module learns about a principal of the current tenant: the id and the display name, never an address. */
public data class PrincipalSummary(
    public val id: UUID,
    public val displayName: String?,
)

/**
 * A page of [PrincipalLookup.search]: the people of the page in the order of the search, the [nextCursor] (null on the last
 * page; opaque, pass it back unchanged with the same query) and how many people match the query in all.
 */
public data class PrincipalSearchPage(
    public val items: List<PrincipalSummary>,
    public val nextCursor: String?,
    public val totalCount: Int,
)

/**
 * The lookup other modules use instead of reading this module's tables (hub ADR 0009, rule 2): to show who someone is and to
 * pick a person by name. It answers only for the tenant of the scope it is called in. It is the .NET module's
 * `IPrincipalLookup`.
 */
public interface PrincipalLookup {
    /**
     * One principal by id, or null when the current tenant has none. Any status: a disabled user is still a name on a record.
     * A display name that contains `@` counts as no name here too (null), so a summary never carries an address.
     */
    public fun get(id: UUID): PrincipalSummary?

    /**
     * The principals with these ids, ordered by id; an unknown id (or one of another tenant) is left out. Any number of ids
     * is answered, looked up in parts of [PrincipalDirectory.MAX_ITEMS].
     */
    public fun getMany(ids: Collection<UUID>): List<PrincipalSummary>

    /**
     * Searches the people of the current tenant by name, for picking one (hub `spec/permissions.md` section 2, "Picking a
     * person"): the **active users** only, each as an id and a display name, never an address. [query] matches the display
     * name only, ignoring case; a display name that contains `@` counts as no name (never matched, returned with a null
     * name), and a user with no name is returned only when [query] is null or empty. The order is ascending by the masked
     * display name (unnamed users last), compared by Unicode code point with no case folding and no locale, then by id as
     * lowercase text, so it is total and the same on every database.
     *
     * @param limit the page size, 1 to [PrincipalDirectory.MAX_ITEMS]; another value is an [IllegalArgumentException].
     * @param cursor the [PrincipalSearchPage.nextCursor] of the previous page, or null for the first; a cursor this method
     *   did not issue, or issued for another [query], is a `400 Eolent.Validation`.
     */
    public fun search(
        query: String?,
        cursor: String?,
        limit: Int,
    ): PrincipalSearchPage
}
