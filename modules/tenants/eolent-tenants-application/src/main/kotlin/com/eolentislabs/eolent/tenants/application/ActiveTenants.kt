package com.eolentislabs.eolent.tenants.application

import com.eolentislabs.eolent.kernel.tenancy.ActiveTenantList
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import java.util.UUID

/** The active tenants, read page by page: the targets of `perTenant` jobs (hub `spec/jobs.md` section 2). */
public class ActiveTenants(
    private val store: TenantStore,
    private val pageSize: Int = DEFAULT_PAGE_SIZE,
) : ActiveTenantList {
    override fun listActive(): List<UUID> {
        val ids = mutableListOf<UUID>()
        var after: TenantPosition? = null
        do {
            val page = store.list(pageSize, after, TenantStatus.ACTIVE, null)
            ids += page.items.map { it.id }
            after = page.items.lastOrNull()?.let { TenantPosition(it.createdAt, it.id) }
        } while (page.hasMore && after != null)
        return ids
    }

    private companion object {
        const val DEFAULT_PAGE_SIZE = 500
    }
}
