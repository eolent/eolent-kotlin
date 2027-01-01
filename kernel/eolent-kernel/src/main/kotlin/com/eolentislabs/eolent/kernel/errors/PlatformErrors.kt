package com.eolentislabs.eolent.kernel.errors

/** The platform codes of hub `spec/error-format.md` sections 2 and 4. This object is the registry in code. */
public object PlatformErrors {
    private fun t(
        code: String,
        status: Int,
    ) = ErrorType(ErrorCode(code), status)

    public val VALIDATION: ErrorType = t("Eolent.Validation", 400)
    public val TENANT_REQUIRED: ErrorType = t("Eolent.TenantRequired", 400)
    public val BAD_REQUEST: ErrorType = t("Eolent.BadRequest", 400)
    public val UNAUTHENTICATED: ErrorType = t("Eolent.Unauthenticated", 401)
    public val FORBIDDEN: ErrorType = t("Eolent.Forbidden", 403)
    public val TENANT_MISMATCH: ErrorType = t("Eolent.TenantMismatch", 403)
    public val TENANT_SUSPENDED: ErrorType = t("Eolent.TenantSuspended", 403)
    public val FEATURE_DISABLED: ErrorType = t("Eolent.FeatureDisabled", 403)
    public val PERMISSION_NOT_HELD: ErrorType = t("Eolent.PermissionNotHeld", 403)
    public val NOT_FOUND: ErrorType = t("Eolent.NotFound", 404)
    public val TENANT_NOT_FOUND: ErrorType = t("Eolent.TenantNotFound", 404)
    public val METHOD_NOT_ALLOWED: ErrorType = t("Eolent.MethodNotAllowed", 405)
    public val NOT_ACCEPTABLE: ErrorType = t("Eolent.NotAcceptable", 406)

    /** A change of roles, grants or role assignments where the deployment takes grants from an external source (hub ADR 0016). */
    public val EXTERNALLY_MANAGED: ErrorType = t("Eolent.ExternallyManaged", 409)

    /** A unique rule of the data refused a save and the module has no answer of its own (hub spec/error-format.md section 4a). */
    public val DUPLICATE: ErrorType = t("Eolent.Duplicate", 409)

    /** A rule of an existing database refused a write to a table of an imported entity (spec/error-format.md section 4b). */
    public val REFUSED_BY_DATABASE: ErrorType = t("Eolent.RefusedByDatabase", 409)
    public val PRECONDITION_FAILED: ErrorType = t("Eolent.PreconditionFailed", 412)
    public val PAYLOAD_TOO_LARGE: ErrorType = t("Eolent.PayloadTooLarge", 413)
    public val UNSUPPORTED_MEDIA_TYPE: ErrorType = t("Eolent.UnsupportedMediaType", 415)
    public val IDEMPOTENCY_KEY_REUSE: ErrorType = t("Eolent.IdempotencyKeyReuse", 422)
    public val PRECONDITION_REQUIRED: ErrorType = t("Eolent.PreconditionRequired", 428)
    public val RATE_LIMITED: ErrorType = t("Eolent.RateLimited", 429)
    public val INTERNAL: ErrorType = t("Eolent.Internal", 500)
    public val UNAVAILABLE: ErrorType = t("Eolent.Unavailable", 503)

    /** Every response-level platform code. */
    public val ALL: List<ErrorType> =
        listOf(
            VALIDATION,
            TENANT_REQUIRED,
            BAD_REQUEST,
            UNAUTHENTICATED,
            FORBIDDEN,
            TENANT_MISMATCH,
            TENANT_SUSPENDED,
            FEATURE_DISABLED,
            PERMISSION_NOT_HELD,
            NOT_FOUND,
            TENANT_NOT_FOUND,
            METHOD_NOT_ALLOWED,
            NOT_ACCEPTABLE,
            EXTERNALLY_MANAGED,
            DUPLICATE,
            REFUSED_BY_DATABASE,
            PRECONDITION_FAILED,
            PAYLOAD_TOO_LARGE,
            UNSUPPORTED_MEDIA_TYPE,
            IDEMPOTENCY_KEY_REUSE,
            PRECONDITION_REQUIRED,
            RATE_LIMITED,
            INTERNAL,
            UNAVAILABLE,
        )

    /**
     * The code for a framework-emitted status with no row of its own (section 2 notes): the listed platform code when
     * the status has exactly one, otherwise `Eolent.BadRequest` for 4xx and `Eolent.Internal` for 5xx.
     */
    public fun forStatus(status: Int): ErrorType {
        require(status in HttpStatuses.ERRORS) { "Not an error status: $status" }
        FRAMEWORK[status]?.let { return it }
        return if (status in HttpStatuses.CLIENT_ERRORS) ErrorType(BAD_REQUEST.code, status) else ErrorType(INTERNAL.code, status)
    }

    /**
     * The exception for a framework-emitted [status] (an unmatched route, an unsupported media type, ...):
     * [NotFoundException] for 404, which has no detail by rule (section 6), and a [PlatformException] for the code
     * [forStatus] gives otherwise. The web layer uses this instead of building a [PlatformException] from
     * [forStatus] itself, which would be refused for 404.
     */
    public fun exceptionFor(status: Int): EolentException =
        if (status == NOT_FOUND.status) NotFoundException() else PlatformException(forStatus(status))

    private val FRAMEWORK: Map<Int, ErrorType> =
        mapOf(
            401 to UNAUTHENTICATED,
            404 to NOT_FOUND,
            405 to METHOD_NOT_ALLOWED,
            406 to NOT_ACCEPTABLE,
            412 to PRECONDITION_FAILED,
            413 to PAYLOAD_TOO_LARGE,
            415 to UNSUPPORTED_MEDIA_TYPE,
            428 to PRECONDITION_REQUIRED,
            429 to RATE_LIMITED,
            503 to UNAVAILABLE,
        )

    /** Item codes of section 4. */
    public object Items {
        public val REQUIRED: ErrorCode = ErrorCode("Eolent.Validation.Required")
        public val INVALID: ErrorCode = ErrorCode("Eolent.Validation.Invalid")
        public val OUT_OF_RANGE: ErrorCode = ErrorCode("Eolent.Validation.OutOfRange")
        public val TOO_LONG: ErrorCode = ErrorCode("Eolent.Validation.TooLong")
        public val TOO_SHORT: ErrorCode = ErrorCode("Eolent.Validation.TooShort")
        public val UNKNOWN_VALUE: ErrorCode = ErrorCode("Eolent.Validation.UnknownValue")
        public val MALFORMED: ErrorCode = ErrorCode("Eolent.Validation.Malformed")
    }
}
