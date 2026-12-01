package com.eolentislabs.eolent.kernel.security

import java.util.UUID

/** What kind of principal makes a call (hub `spec/permissions.md`, `spec/audit.md`). */
public enum class PrincipalKind {
    /** A person, bound to one tenant. */
    USER,

    /** A coding or business agent acting for a user ([onBehalfOf][Caller.onBehalfOf]). */
    AGENT,

    /** An operator of the deployment, bound to no tenant. */
    HOST,
}

/**
 * The authenticated principal of the current call.
 *
 * [tenantId] is the tenant the principal belongs to (the token's `tenant_id` claim); it is null for a host principal.
 * The tenant the call acts in is in [com.eolentislabs.eolent.kernel.tenancy.TenantContext], which differs from
 * [tenantId] only when a host principal switches into a tenant.
 */
public data class Caller(
    val kind: PrincipalKind,
    val id: UUID,
    val tenantId: UUID? = null,
    val onBehalfOf: UUID? = null,
) {
    init {
        require(kind != PrincipalKind.HOST || tenantId == null) { "A host principal belongs to no tenant." }
        require(kind == PrincipalKind.HOST || tenantId != null) { "A user or agent belongs to a tenant." }
        require(kind == PrincipalKind.AGENT || onBehalfOf == null) { "Only an agent acts on behalf of a user." }
        require(kind != PrincipalKind.AGENT || onBehalfOf != null) { "An agent always acts on behalf of a user." }
    }

    /** True for a principal bound to no tenant. */
    public val isHost: Boolean get() = kind == PrincipalKind.HOST
}
