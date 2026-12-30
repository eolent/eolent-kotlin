package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.manifest.ManifestOperation
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.BoundTenantProvider
import java.util.UUID

/**
 * The permissions that create rows of a `boundTenant` entity (a `POST` on its collection). In any tenant but the module's
 * bound tenant they pass no check, the tenant administrator's included (hub `spec/permissions.md` section 4), so no other
 * tenant can write rows that the bound tenant would see. The grants are unchanged: an administrator of another tenant
 * still holds the permission to put it into a role.
 */
public class BoundCreatePermissions(
    modules: ModuleSet,
    private val provider: BoundTenantProvider,
) {
    private val byPermission: Map<PermissionName, Set<String>> =
        modules.manifests
            .flatMap { manifest -> creates(manifest).map { PermissionName(checkNotNull(it.permission)) to manifest.name } }
            .groupBy({ it.first }, { it.second })
            .mapValues { it.value.toSet() }

    /** Whether [permission] passes no check in [tenantId]. */
    public fun refuses(
        permission: PermissionName,
        tenantId: UUID?,
    ): Boolean {
        val modules = byPermission[permission] ?: return false
        return tenantId == null || modules.any { provider.boundTenant(it) != tenantId }
    }

    public companion object {
        /** The operations of [manifest] that create rows of a bound-tenant entity and need a permission. */
        public fun creates(manifest: ModuleManifest): List<ManifestOperation> {
            val bound =
                manifest.entities
                    .filter { it.boundTenant }
                    .map { it.name }
                    .toSet()
            return manifest.operations.filter {
                it.method == "POST" && '{' !in it.path && it.entity in bound && it.permission != null
            }
        }
    }
}
