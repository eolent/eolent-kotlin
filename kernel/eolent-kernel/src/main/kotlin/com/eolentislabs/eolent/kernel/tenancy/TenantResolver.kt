package com.eolentislabs.eolent.kernel.tenancy

import java.util.UUID

/** What a request says about its tenant, before anything is looked up. */
public data class TenantSignals(
    val authenticated: Boolean,
    /** The token's `tenant_id` claim; null for a host principal or an unauthenticated request. */
    val tokenTenantId: UUID? = null,
    /** The raw `X-Eolent-Tenant` header. */
    val header: String? = null,
    /** The request host, without the port. */
    val hostName: String? = null,
) {
    init {
        require(authenticated || tokenTenantId == null) { "A token tenant comes only with an authenticated request." }
    }

    public val isTenantPrincipal: Boolean get() = authenticated && tokenTenantId != null
    public val isHostPrincipal: Boolean get() = authenticated && tokenTenantId == null
}

/** The outcome of tenant resolution: a tenant, no tenant (allowed), or an error. */
public data class TenantResolution(
    val tenant: TenantInfo? = null,
    val error: TenantError? = null,
) {
    public val succeeded: Boolean get() = error == null
}

/** Tenant resolution as defined by hub `spec/tenancy.md` sections 2, 3 and 5. Pure logic: the web layer feeds it. */
public object TenantResolver {
    public const val HEADER_NAME: String = "X-Eolent-Tenant"

    // The canonical 8-4-4-4-12 form only. java.util.UUID.fromString also accepts shortened groups such as "1-2-3-4-5",
    // which is not a UUID in the sense of the specification.
    private val CANONICAL_UUID = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

    /**
     * Resolves the tenant of a request for an operation of kind [operation].
     *
     * [canSwitchTenants] answers whether the caller holds `Tenants.Tenants.Switch`; it is asked only for a host
     * principal that names a tenant, and always before any tenant is looked up.
     */
    public fun resolve(
        signals: TenantSignals,
        operation: Tenancy,
        directory: TenantDirectory,
        options: TenancyOptions,
        canSwitchTenants: () -> Boolean,
    ): TenantResolution {
        // A single deployment resolves nothing (section 2a): the header and the host name are not even read.
        options.builtInTenant?.let { builtIn ->
            return TenantResolution(tenant = builtIn.takeIf { operation == Tenancy.TENANT_SCOPED })
        }
        // The format check comes before the permission check and any lookup.
        val headerId =
            signals.header?.let { raw ->
                if (!CANONICAL_UUID.matches(raw)) return fail(TenantError.INVALID_HEADER)
                UUID.fromString(raw)
            }
        val label = hostLabel(signals.hostName, options)
        return if (signals.isTenantPrincipal) {
            resolveTenantPrincipal(signals.tokenTenantId!!, headerId, label, operation, directory)
        } else {
            resolveOther(signals, headerId, label, operation, directory, options, canSwitchTenants)
        }
    }

    /** The first label of [host] when it is `<label>.<baseDomain>` and the label is not reserved; otherwise null. */
    public fun hostLabel(
        host: String?,
        options: TenancyOptions,
    ): String? {
        val base = options.baseDomain?.trimStart('.')
        if (base.isNullOrEmpty() || host.isNullOrEmpty()) return null
        // A fully qualified name may end with a dot ("alpha.example.test."); it names the same host.
        val name = host.removeSuffix(".")
        val suffix = ".${base.removeSuffix(".")}"
        if (!name.endsWith(suffix, ignoreCase = true)) return null
        val label = name.dropLast(suffix.length)
        if (label.isEmpty() || label.contains('.')) return null
        if (options.reservedLabels.any { it.equals(label, ignoreCase = true) }) return null
        return label.lowercase()
    }

    private fun resolveTenantPrincipal(
        tokenTenant: UUID,
        headerId: UUID?,
        label: String?,
        operation: Tenancy,
        directory: TenantDirectory,
    ): TenantResolution {
        val tenant = directory.findById(tokenTenant) ?: return fail(TenantError.UNAUTHENTICATED)
        // A tenant principal never learns whether another tenant exists: any other tenant named is a mismatch.
        if (headerId != null && headerId != tokenTenant) return fail(TenantError.MISMATCH)
        if (label != null) {
            val named = directory.findBySlug(label)
            if (named == null || named.id != tokenTenant) return fail(TenantError.MISMATCH)
        }
        return finish(tenant, operation, canActInSuspended = false)
    }

    private fun resolveOther(
        signals: TenantSignals,
        headerId: UUID?,
        label: String?,
        operation: Tenancy,
        directory: TenantDirectory,
        options: TenancyOptions,
        canSwitchTenants: () -> Boolean,
    ): TenantResolution {
        var canActInSuspended = false
        val namesTenant = headerId != null || label != null || options.onlyTenantId != null
        if (namesTenant && signals.isHostPrincipal) {
            // Checked before any lookup, so the answer never depends on whether the tenant exists.
            if (!canSwitchTenants()) return fail(TenantError.FORBIDDEN)
            canActInSuspended = true
        }
        val named = lookUpNamed(headerId, label, directory)
        if (named.error != null) return named
        val tenant =
            named.tenant
                ?: options.onlyTenantId?.let { directory.findById(it) ?: return fail(TenantError.NOT_FOUND) }
                ?: return if (operation == Tenancy.TENANT_SCOPED) fail(TenantError.REQUIRED) else TenantResolution()
        return finish(tenant, operation, canActInSuspended)
    }

    /**
     * Steps 2 and 3 for a caller that is not a tenant principal: the tenant named by the header and by the host
     * label, which must agree. No tenant named is a success with no tenant.
     *
     * For an unauthenticated caller the answer shows whether the tenant exists (404) and whether it is suspended
     * (403 TenantSuspended, in [finish]). The specification accepts this on purpose: slugs are public because they
     * appear in host names, tenant ids are unguessable, and section 6 requires TenantSuspended for unauthenticated
     * requests naming a suspended tenant (spec/tenancy.md sections 5 and 6, error-format.md section 6).
     */
    private fun lookUpNamed(
        headerId: UUID?,
        label: String?,
        directory: TenantDirectory,
    ): TenantResolution {
        val fromHeader = headerId?.let { directory.findById(it) ?: return fail(TenantError.NOT_FOUND) }
        val fromHost = label?.let { directory.findBySlug(it) ?: return fail(TenantError.NOT_FOUND) }
        if (fromHeader != null && fromHost != null && fromHeader.id != fromHost.id) return fail(TenantError.MISMATCH)
        return TenantResolution(tenant = fromHeader ?: fromHost)
    }

    private fun finish(
        tenant: TenantInfo,
        operation: Tenancy,
        canActInSuspended: Boolean,
    ): TenantResolution {
        // Resolution ran and its errors applied; a `none` operation establishes no tenant, so it cannot touch tenant data.
        if (operation == Tenancy.NONE) return TenantResolution()
        if (tenant.status == TenantStatus.SUSPENDED && !canActInSuspended) return fail(TenantError.SUSPENDED)
        return TenantResolution(tenant = tenant)
    }

    private fun fail(error: TenantError): TenantResolution = TenantResolution(error = error)
}
