package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext

/**
 * The list of deleted records (hub `spec/soft-delete.md` section 4) for the list handler of a soft-deletable entity.
 * The list declares `ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)` and asks [requestsDeleted]; on
 * `true` it reads the rows through `SoftDeleteViews.including` and shows `deletedAt` and `deletedBy`.
 */
public class SoftDeleteEndpoints(
    private val access: AccessEvaluator,
) {
    /**
     * True for `filter[deleted]=true`, false for none or `false`. Asking for deleted records needs [restorePermission] or
     * [purgePermission]: another caller gets `403 Eolent.Forbidden`. More than one value is `400`.
     */
    public fun requestsDeleted(
        request: ListRequest,
        restorePermission: String,
        purgePermission: String,
    ): Boolean {
        val values = request.equal[DELETED] ?: return false
        if (values.size != 1) throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("filter[$DELETED]"))
        if (values.single() != true) return false
        if (!mayList(restorePermission, purgePermission)) throw PlatformException(PlatformErrors.FORBIDDEN)
        return true
    }

    private fun mayList(
        restorePermission: String,
        purgePermission: String,
    ): Boolean {
        val caller = TenantContext.currentCaller ?: return false
        val tenant = TenantContext.currentTenantId
        return listOf(restorePermission, purgePermission).any { access.holds(caller, tenant, PermissionName(it)) }
    }

    public companion object {
        /** The name of the list filter. */
        public const val DELETED: String = "deleted"
    }
}
