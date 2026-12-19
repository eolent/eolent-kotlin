package com.eolentislabs.eolent.identity.contracts

import java.util.UUID

/** The events the identity module publishes. */
public object IdentityEvents {
    public const val USER_INVITED: String = "identity.user.invited"

    /** A person signed in for the first time and was bound to its invitation, or was created by auto-provisioning. */
    public const val USER_ACTIVATED: String = "identity.user.activated"
    public const val USER_DISABLED: String = "identity.user.disabled"
    public const val USER_ENABLED: String = "identity.user.enabled"

    /** A person's user was moved to the issuer and subject of a new identity provider (hub ADR 0037). */
    public const val USER_MOVED: String = "identity.user.moved"

    /** An administrator took a user's issuer and subject away and invited the person again (hub ADR 0037). */
    public const val USER_SIGN_IN_RESET: String = "identity.user.sign-in-reset"
    public const val ROLE_CREATED: String = "identity.role.created"
    public const val ROLE_DELETED: String = "identity.role.deleted"
    public const val ROLE_GRANTS_CHANGED: String = "identity.role.grants-changed"
    public const val ROLE_ASSIGNED: String = "identity.role.assigned"
    public const val ROLE_UNASSIGNED: String = "identity.role.unassigned"
}

/** The data of the user events: no address and no name, only the id. */
public data class UserEventData(
    val userId: UUID,
)

/** The data of `identity.user.sign-in-reset`: the user's id and whether the address changed. */
public data class UserSignInResetEventData(
    val userId: UUID,
    val emailChanged: Boolean,
)

/** The data of the role events. */
public data class RoleEventData(
    val roleId: UUID,
    val name: String,
)

/** The data of the events of a role given to or taken from a user. */
public data class RoleAssignmentEventData(
    val userId: UUID,
    val roleId: UUID,
)
