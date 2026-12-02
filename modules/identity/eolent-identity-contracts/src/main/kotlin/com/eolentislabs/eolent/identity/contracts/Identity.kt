package com.eolentislabs.eolent.identity.contracts

import java.util.UUID

/** The events the identity module publishes. */
public object IdentityEvents {
    public const val ROLE_CREATED: String = "identity.role.created"
    public const val ROLE_DELETED: String = "identity.role.deleted"
    public const val ROLE_GRANTS_CHANGED: String = "identity.role.grants-changed"
}

/** The data of the role events. */
public data class RoleEventData(
    val roleId: UUID,
    val name: String,
)
