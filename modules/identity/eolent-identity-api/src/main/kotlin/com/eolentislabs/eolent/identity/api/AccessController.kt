package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenancyOptions
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.web.security.EolentOperation
import com.eolentislabs.eolent.web.security.TenantFeatures
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** A permission a role may be granted. */
public data class PermissionResponse(
    val name: String,
    val parent: String?,
    val module: String,
)

/** The body of `identityPermissionsList`. */
public data class PermissionListResponse(
    val items: List<PermissionResponse>,
)

/**
 * `GET /api/v1/me/access` (hub `spec/permissions.md` section 4): what the caller may do in the resolved tenant, and
 * `GET /api/v1/permissions`: what a role may be granted.
 */
@RestController
public class AccessController(
    private val access: AccessEvaluator,
    private val modules: ModuleSet,
    private val tenants: ObjectProvider<TenantDirectory>,
    private val tenancy: TenancyOptions,
    private val tenantFeatures: ObjectProvider<TenantFeatures>,
) {
    @GetMapping("/api/v1/me/access")
    @EolentOperation("identityMeAccessGet", authenticated = true)
    public fun me(response: HttpServletResponse): Map<String, Any?> {
        val tenantId = TenantContext.requireTenantId()
        val caller = checkNotNull(TenantContext.currentCaller)
        response.setHeader("Cache-Control", "private, no-store")
        // The caller's own user record: the id `ownerUserId` carries on the rows they create (the record scope's person; an
        // agent is the user it acts for). A host principal has none in the tenant, so the property is left out.
        val userId = if (caller.isHost) null else caller.onBehalfOf ?: caller.id
        return linkedMapOf(
            // The deployment's tenancy mode (hub spec/permissions.md section 4, ADR 0017).
            "tenancy" to tenancy.mode.name.lowercase(),
            "tenantId" to tenantId.toString(),
            "tenantName" to tenants.ifAvailable?.findById(tenantId)?.name,
            "userId" to userId?.toString(),
            // What the request checks apply in this tenant: a switched host principal's too, and the tenant's overrides.
            "permissions" to access.effectivePermissions(caller, tenantId).map { it.toString() }.sorted(),
            "features" to
                modules.features
                    .effective(tenantFeatures.getIfAvailable { TenantFeatures.NONE }.overrides(tenantId))
                    .map { (name, value) -> name.toString() to value.toString() }
                    .toMap(),
        ).also { if (userId == null) it.remove("userId") }
    }

    /** Every permission of tenant scope an installed module declares, with its parent and module. */
    @GetMapping("/api/v1/permissions")
    @EolentOperation("identityPermissionsList")
    public fun permissions(): PermissionListResponse =
        PermissionListResponse(
            modules.permissions.all
                .filter { it.scope == PermissionScope.TENANT }
                .sortedBy { it.name.toString() }
                .map { PermissionResponse(it.name.toString(), it.parent?.toString(), it.name.module) },
        )
}
