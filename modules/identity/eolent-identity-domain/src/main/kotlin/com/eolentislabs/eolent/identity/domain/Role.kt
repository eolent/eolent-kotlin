package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.UUID

/**
 * A role of a tenant: a named set of permissions (hub `spec/permissions.md` section 2). The tenant's administrator role is
 * built in: it holds every tenant permission of the installed modules, computed when it is checked, and cannot be
 * changed or deleted.
 */
public class Role(
    public val id: UUID,
    public val tenantId: UUID,
    public var name: String,
    public var description: String?,
    public val isAdministrator: Boolean,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    /** The version the API shows as the ETag. */
    public var version: String,
) {
    /** The name as it is compared: trimmed and lower case, so two roles cannot differ only by case. */
    public val normalizedName: String get() = normalize(name)

    public companion object {
        public const val NAME_LENGTH: Int = 100
        public const val DESCRIPTION_LENGTH: Int = 500

        /** The name of the built-in administrator role, reserved in every tenant. */
        public const val ADMINISTRATOR_NAME: String = "Tenant administrator"

        /**
         * The start of the names of the development seed's own roles (`seed:<principal id>`), tenant and host: reserved
         * for the seed, so it never takes over a role somebody made.
         */
        public const val SEED_PREFIX: String = "seed:"

        public fun normalize(name: String): String = name.trim().lowercase()
    }
}
