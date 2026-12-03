package com.eolentislabs.eolent.identity.domain

import java.time.Instant
import java.util.UUID

/**
 * A person who operates the deployment as a whole, bound to no tenant (hub `spec/permissions.md` section 2): the id the
 * kernel sees as the `sub` of a host principal, known by the issuer and subject the identity provider sends for the
 * person. Holds host roles. Versioned.
 */
public class HostOperator(
    public val id: UUID,
    public val issuer: String,
    public val subject: String,
    public var displayName: String?,
    /** [PrincipalStatus.ACTIVE] or [PrincipalStatus.DISABLED]: an operator is registered by its subject, never invited. */
    public var status: PrincipalStatus,
    public var lastSeenAt: Instant?,
    public val createdAt: Instant,
    public var updatedAt: Instant,
    public var version: String,
)
