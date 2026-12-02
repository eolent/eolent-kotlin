package com.eolentislabs.eolent.tenants.domain

import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import java.time.Instant
import java.util.UUID

/** A tenant of the deployment (hub `spec/tenancy.md` section 1): id, slug, name and status. Not tenant-scoped. */
public class Tenant(
    public val id: UUID,
    public var slug: String,
    public var name: String,
    public var status: TenantStatus,
    /** When the tenant was suspended; null while it is active. */
    public var suspendedAt: Instant?,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    /** The version the API shows as the ETag; every change gets a new one. */
    public var version: String,
)

/** A slug a rename gave up, held for a cooldown so another instance cannot still map it to the old tenant. */
public class ReleasedSlug(
    public val slug: String,
    public val tenantId: UUID,
    public val releasedAt: Instant,
)

/** The address of the first administrator of a new tenant, kept only until the identity module takes it over. */
public class PendingAdministrator(
    public val tenantId: UUID,
    public val email: String,
    public val createdAt: Instant,
)

/** The rules of a tenant slug (hub `spec/tenancy.md` section 1): a DNS label of 3 to 63 lowercase letters, digits, hyphens. */
public object TenantSlugRules {
    public const val MIN_LENGTH: Int = 3
    public const val MAX_LENGTH: Int = 63
    private val PATTERN = Regex("^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?$")

    public fun isValid(slug: String?): Boolean = slug != null && slug.length in MIN_LENGTH..MAX_LENGTH && PATTERN.matches(slug)
}
