package com.eolentislabs.eolent.kernel.errors

/** Where a validation problem is: exactly one of a body pointer or a parameter, or neither for the whole request. */
public sealed interface ProblemLocation {
    /** A JSON Pointer (RFC 6901) into the request body, for example `/email`. */
    public data class Pointer(
        val pointer: String,
    ) : ProblemLocation {
        init {
            require(pointer.isEmpty() || pointer.startsWith("/")) { "A JSON Pointer is empty or starts with '/': $pointer" }
        }
    }

    /** The name of a query parameter or header. */
    public data class Parameter(
        val name: String,
    ) : ProblemLocation

    /** The request as a whole. */
    public data object Request : ProblemLocation
}

/** One item of a validation error (hub `spec/error-format.md` section 4). [detail] is a message key's text, localized later. */
public data class ValidationItem(
    val code: ErrorCode,
    val location: ProblemLocation = ProblemLocation.Request,
    val detail: String? = null,
)

/**
 * A failure that becomes a problem details response. The web layer renders it; code in modules throws it.
 *
 * [detail] MUST NOT echo secrets (section 6). For a 5xx the web layer never shows [detail] or the cause.
 */
public open class EolentException(
    public val type: ErrorType,
    public val detail: String? = null,
    cause: Throwable? = null,
) : RuntimeException(detail ?: type.code.value, cause)

/** `400 Eolent.Validation` with every violation found, capped at [MAX_ITEMS] (section 4). */
public class ValidationException(
    items: List<ValidationItem>,
) : EolentException(PlatformErrors.VALIDATION) {
    init {
        require(items.isNotEmpty()) { "A validation error has at least one item." }
    }

    /** The items in the response: at most [MAX_ITEMS]. */
    public val items: List<ValidationItem> = items.take(MAX_ITEMS)

    /** True when [items] was capped and omits some violations; the response then carries `errorsTruncated: true`. */
    public val truncated: Boolean = items.size > MAX_ITEMS

    public companion object {
        public const val MAX_ITEMS: Int = 100

        /** A single-item validation error. */
        public fun of(
            code: ErrorCode,
            location: ProblemLocation = ProblemLocation.Request,
            detail: String? = null,
        ): ValidationException = ValidationException(listOf(ValidationItem(code, location, detail)))
    }
}

/**
 * `404 Eolent.NotFound`. Thrown alike for "does not exist" and "exists only in another tenant" (section 6), so it
 * carries no detail about which.
 */
public class NotFoundException : EolentException(PlatformErrors.NOT_FOUND)

/** A module's own condition (a `409` state conflict or a business-rule `422`), with a module code. */
public class ModuleException(
    type: ErrorType,
    detail: String? = null,
) : EolentException(type, detail) {
    init {
        require(!type.code.isPlatform) { "Module conditions use a module code, not ${type.code}." }
        require(type.status == 409 || type.status == 422) { "A module condition is 409 or 422, not ${type.status}." }
    }
}
