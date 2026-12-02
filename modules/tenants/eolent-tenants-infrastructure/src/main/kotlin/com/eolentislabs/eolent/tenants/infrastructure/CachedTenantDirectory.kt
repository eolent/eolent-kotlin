package com.eolentislabs.eolent.tenants.infrastructure

import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.tenants.application.TenantCacheInvalidator
import com.eolentislabs.eolent.tenants.application.TenantStore
import com.eolentislabs.eolent.tenants.application.TenantsOptions
import com.eolentislabs.eolent.tenants.domain.Tenant
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * The [TenantDirectory] of tenant resolution over the tenants' table, with a short cache: every request resolves its
 * tenant, so the cache spares the database. A change made here drops its entries at once
 * ([TenantCacheInvalidator]); a change made by another instance reaches this one within the cache duration (which is why
 * a slug a rename gave up stays taken longer than that).
 */
public class CachedTenantDirectory(
    private val store: TenantStore,
    private val options: TenantsOptions,
    private val clock: Clock,
) : TenantDirectory,
    TenantCacheInvalidator {
    private class Entry(
        val tenant: TenantInfo?,
        val expiresAt: Instant,
    )

    private val entries = ConcurrentHashMap<String, Entry>()
    private val generation = AtomicLong()

    override fun findById(id: UUID): TenantInfo? = find("id:$id") { store.get(id) }

    override fun findBySlug(slug: String): TenantInfo? = find("slug:$slug") { store.findBySlug(slug) }

    override fun invalidate(
        tenantId: UUID,
        slugs: Collection<String>,
    ) {
        generation.incrementAndGet()
        entries.remove("id:$tenantId")
        slugs.forEach { entries.remove("slug:$it") }
    }

    private fun find(
        key: String,
        load: () -> Tenant?,
    ): TenantInfo? {
        val now = clock.instant()
        entries[key]?.takeIf { it.expiresAt > now }?.let { return it.tenant }
        val seen = generation.get()
        // A plain read: it joins the caller's transaction when there is one, and needs none.
        val found = load()?.let { TenantInfo(it.id, it.slug, it.status, it.name) }
        // A change that committed while this read ran makes its result possibly stale: it is not kept.
        if (!options.directoryCacheDuration.isZero && generation.get() == seen) {
            val expires = now + (if (found == null) MISS else options.directoryCacheDuration)
            if (entries.size >= MAX_ENTRIES) entries.entries.removeIf { it.value.expiresAt <= now }
            if (entries.size < MAX_ENTRIES) {
                entries[key] = Entry(found, expires)
                if (found != null) {
                    // One read fills both ways to find the tenant.
                    entries["id:${found.id}"] = Entry(found, expires)
                    entries["slug:${found.slug}"] = Entry(found, expires)
                }
            }
        }
        return found
    }

    private companion object {
        val MISS: Duration = Duration.ofSeconds(2)
        const val MAX_ENTRIES = 10_000
    }
}
