package com.eolentislabs.eolent.kernel.tenancy

/** An error of tenant resolution: the HTTP status and the error code of hub `spec/tenancy.md` section 5. */
public data class TenantError(
    val status: Int,
    val code: String,
    /** For a validation error, the parameter it concerns. */
    val parameter: String? = null,
) {
    public companion object {
        public val INVALID_HEADER: TenantError = TenantError(400, "Eolent.Validation", TenantResolver.HEADER_NAME)
        public val REQUIRED: TenantError = TenantError(400, "Eolent.TenantRequired")
        public val NOT_FOUND: TenantError = TenantError(404, "Eolent.TenantNotFound")
        public val MISMATCH: TenantError = TenantError(403, "Eolent.TenantMismatch")
        public val SUSPENDED: TenantError = TenantError(403, "Eolent.TenantSuspended")
        public val FORBIDDEN: TenantError = TenantError(403, "Eolent.Forbidden")
        public val UNAUTHENTICATED: TenantError = TenantError(401, "Eolent.Unauthenticated")
    }
}

/** Thrown when tenant-scoped data is touched with no tenant context. Fail closed: never a query across tenants. */
public class TenantRequiredException(
    message: String = "This needs a tenant context, and there is none (hub spec/tenancy.md section 4, fail closed).",
) : IllegalStateException(message)
