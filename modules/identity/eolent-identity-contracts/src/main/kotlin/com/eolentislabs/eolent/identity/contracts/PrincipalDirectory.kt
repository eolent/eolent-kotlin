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
     * The contacts of the active users with these [ids]; an unknown, invited, disabled or agent id is left out.
     *
     * @throws IllegalArgumentException for more than [MAX_ITEMS] ids.
     */
    public fun contacts(ids: Collection<UUID>): List<PrincipalContact>

    public companion object {
        /** The most principals [roleHolderIds] returns. */
        public const val MAX_HOLDERS: Int = 1000

        /** The most ids [contacts] accepts. */
        public const val MAX_ITEMS: Int = 200
    }
}
