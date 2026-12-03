package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.UUID

/**
 * A role of the deployment: a named set of host permissions given to host operators. The host administrator role is
 * built in (hub ADR 0011, point (b)): it holds every host permission of the installed modules, computed when it is
 * checked, and cannot be changed or deleted.
 */
public class HostRole(
    public val id: UUID,
    public val name: String,
    public val description: String?,
    public val isAdministrator: Boolean,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    /** The version the API shows as the ETag; a change of the role's grants or holders changes it. */
    public var version: String,
) {
    /** The name as it is compared: trimmed and lower case. */
    public val normalizedName: String get() = Role.normalize(name)

    public companion object {
        /** The name of the built-in host administrator role, reserved. */
        public const val ADMINISTRATOR_NAME: String = "Host administrator"
    }
}
