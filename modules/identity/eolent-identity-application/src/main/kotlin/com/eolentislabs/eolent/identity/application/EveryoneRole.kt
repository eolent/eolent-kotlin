package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import java.time.Instant
import java.util.UUID

/**
 * The built-in Everyone role as the roles API shows it (hub ADR 0038, `spec/permissions.md` section 2): made when it is read
 * from the installed modules' declarations and never stored, so it has no assignments, no stored grants, and nothing to
 * change. Its permissions are what [PermissionCatalog.everyonePermissions] says now.
 */
public object EveryoneRole {
    /** The role of [tenantId]. Its creation time is the epoch, so it sorts before every stored role. */
    public fun of(
        tenantId: UUID,
        catalog: PermissionCatalog,
    ): Role =
        Role(
            Role.EVERYONE_ID,
            tenantId,
            Role.EVERYONE_NAME,
            "Held by every active user of the tenant. It cannot be changed, assigned, taken away or deleted.",
            false,
            Instant.EPOCH,
            Instant.EPOCH,
            // The ETag follows the permissions: an upgrade that adds one changes it.
            "everyone-" + Integer.toHexString(permissions(catalog).hashCode()),
            isEveryone = true,
        )

    /** The permissions of the role, sorted. */
    public fun permissions(catalog: PermissionCatalog): List<String> = catalog.everyonePermissions.map { it.toString() }.sorted()
}
