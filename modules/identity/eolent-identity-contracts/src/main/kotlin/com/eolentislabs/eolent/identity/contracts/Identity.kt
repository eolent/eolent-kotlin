package com.eolentislabs.eolent.identity.contracts

import java.util.UUID

/** The events the identity module publishes. */
public object IdentityEvents {
    public const val USER_INVITED: String = "identity.user.invited"

    /** A person signed in for the first time and was bound to its invitation, or was created by auto-provisioning. */
    public const val USER_ACTIVATED: String = "identity.user.activated"
    public const val USER_DISABLED: String = "identity.user.disabled"
    public const val USER_ENABLED: String = "identity.user.enabled"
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
