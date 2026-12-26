package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.UUID

/**
 * A role of a tenant: a named set of permissions (hub `spec/permissions.md` section 2). The tenant's administrator role is
 * built in: it holds every tenant permission of the installed modules, computed when it is checked, and cannot be
 * changed or deleted. So is Everyone ([isEveryone]), which is not even stored.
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
    /**
     * The built-in Everyone role (hub ADR 0038): never stored, made by the application when it is read, held by every active
     * user of the tenant, and never changed, assigned, taken away or deleted.
     */
    public val isEveryone: Boolean = false,
) {
    /** The name as it is compared: trimmed and lower case, so two roles cannot differ only by case. */
    public val normalizedName: String get() = normalize(name)

    public companion object {
        public const val NAME_LENGTH: Int = 100
        public const val DESCRIPTION_LENGTH: Int = 500

        /** The name of the built-in administrator role, reserved in every tenant. */
        public const val ADMINISTRATOR_NAME: String = "Tenant administrator"

        /** The name of the built-in Everyone role, reserved in every tenant. */
        public const val EVERYONE_NAME: String = "Everyone"

        /**
         * The id the Everyone role has in every tenant: it is not stored, so its id is the same constant everywhere. The
         * hub contract (`spec/permissions.md`) fixes the value; a change starts with a hub pull request.
         */
        public val EVERYONE_ID: UUID = UUID.fromString("e0000000-0000-4000-8000-000000000001")

        /**
         * The start of the names of the development seed's own roles (`seed:<principal id>`), tenant and host: reserved
         * for the seed, so it never takes over a role somebody made.
         */
        public const val SEED_PREFIX: String = "seed:"

        public fun normalize(name: String): String = name.trim().lowercase()
    }
}
