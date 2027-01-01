package com.eolentislabs.eolent.kernel.errors

/** Where a validation problem is: exactly one of a body pointer or a parameter, or neither for the whole request. */
public sealed interface ProblemLocation {
    /** A JSON Pointer (RFC 6901) into the request body, for example `/email`. */
    public data class Pointer(
        val pointer: String,
    ) : ProblemLocation {
        init {
            require(pointer.isEmpty() || pointer.startsWith("/")) { "A JSON Pointer is empty or starts with '/': $pointer" }
            require(!INVALID_ESCAPE.containsMatchIn(pointer)) { "In a JSON Pointer '~' is followed only by 0 or 1: $pointer" }
        }

        private companion object {
            // RFC 6901: '~' only as '~0' (for '~') or '~1' (for '/').
            val INVALID_ESCAPE = Regex("~(?![01])")
        }
    }

    /** The name of a query parameter or header. */
    public data class Parameter(
        val name: String,
    ) : ProblemLocation {
        init {
            require(name.isNotBlank()) { "A parameter location names the parameter." }
        }
    }

    /** The request as a whole. */
    public data object Request : ProblemLocation
}

/**
 * One item of a validation error (hub `spec/error-format.md` section 4). The response's `detail` of an item of a
 * validation error is the localized message `<code>.Detail`, formatted with [arguments]; a message whose argument is
 * missing or null is left out. Unlike the arguments of an [EolentException], they do not become properties of the
 * response. A module lists the names in the `arguments` of the code in its manifest. [detail] is used only for
 * `Eolent.PermissionNotHeld`, where it is the permission's name. [confirm] is set on a warning that the caller may
 * confirm (hub `spec/warnings.md`): the key that does it.
 */
public data class ValidationItem(
    val code: ErrorCode,
    val location: ProblemLocation = ProblemLocation.Request,
    val detail: String? = null,
    val arguments: Map<String, Any?> = emptyMap(),
    val confirm: String? = null,
) {
    /** For modules compiled before items had [confirm]: they call this constructor of the compiled class. */
    @Deprecated("Kept for compiled code only.", level = DeprecationLevel.HIDDEN)
    public constructor(
        code: ErrorCode,
        location: ProblemLocation = ProblemLocation.Request,
        detail: String? = null,
        arguments: Map<String, Any?> = emptyMap(),
    ) : this(code, location, detail, arguments, null)

    /** For modules compiled before items had [arguments]: they call this constructor of the compiled class. */
    @Deprecated("Kept for compiled code only.", level = DeprecationLevel.HIDDEN)
    public constructor(
        code: ErrorCode,
        location: ProblemLocation = ProblemLocation.Request,
        detail: String? = null,
    ) : this(code, location, detail, emptyMap(), null)

    /** Names the arguments without their values, so an item that is logged does not put them in the log. */
    override fun toString(): String =
        "ValidationItem(code=$code, location=$location, detail=$detail, arguments=${arguments.keys}, warning=${confirm != null})"
}

/**
 * A failure that becomes a problem details response. The web layer renders it; code in modules throws one of the
 * subclasses, each of which keeps the rules of its kind of error. The constructor is protected so those rules cannot
 * be bypassed by throwing the base type.
 *
 * The response's `detail` is the localized message `<code>.Detail`, formatted with [arguments], which also become
 * extension properties of the problem details (hub `spec/localization.md` section 4). [detail] is not shown: it is the
 * English text for logs. Neither may echo secrets (section 6).
 */
public abstract class EolentException protected constructor(
    public val type: ErrorType,
    public val detail: String? = null,
    cause: Throwable? = null,
    /**
     * The named arguments of the code's messages; a module lists them in the manifest's `errors` entry. A message whose
     * argument is missing or null is not shown (no placeholder ever is), so a null for an optional argument drops the
     * response's `detail` unless another culture's message does not use it.
     */
    public val arguments: Map<String, Any?> = emptyMap(),
) : RuntimeException(detail ?: type.code.value, cause)

/**
 * A platform error with no rules of its own beyond its code, for example `403 Eolent.Forbidden` or
 * `412 Eolent.PreconditionFailed`. The codes that have their own class are refused: `Eolent.Validation`
 * ([ValidationException], which needs items) and `Eolent.NotFound` ([NotFoundException], which has no detail).
 */
public class PlatformException(
    type: ErrorType,
    detail: String? = null,
    cause: Throwable? = null,
    arguments: Map<String, Any?> = emptyMap(),
) : EolentException(type, detail, cause, arguments) {
    init {
        require(type.code.isPlatform) { "${type.code} is not a platform code; use ModuleException." }
        require(type.code != PlatformErrors.VALIDATION.code) { "Use ValidationException for ${type.code}." }
        require(type.code != PlatformErrors.NOT_FOUND.code) { "Use NotFoundException for ${type.code}." }
        require(type.code != PlatformErrors.PERMISSION_NOT_HELD.code) { "Use PermissionNotHeldException for ${type.code}." }
        // One code, one status (section 3): a registered row as it is, or the framework fallbacks Eolent.BadRequest
        // (any 4xx) and Eolent.Internal (any 5xx). This also keeps item codes out of responses.
        val fallback =
            (type.code == PlatformErrors.BAD_REQUEST.code && type.status in HttpStatuses.CLIENT_ERRORS) ||
                (type.code == PlatformErrors.INTERNAL.code && type.status in HttpStatuses.SERVER_ERRORS)
        require(fallback || type in PlatformErrors.ALL) { "$type is not in the platform registry." }
    }
}

/** `400 Eolent.Validation` with every violation found, capped at [MAX_ITEMS] (section 4). */
public class ValidationException(
    items: List<ValidationItem>,
) : EolentException(PlatformErrors.VALIDATION) {
    init {
        require(items.isNotEmpty()) { "A validation error has at least one item." }
    }

    /** The items in the response: at most [MAX_ITEMS]; where the list is cut, the errors stay before the warnings. */
    public val items: List<ValidationItem> = items.sortedBy { it.confirm != null }.take(MAX_ITEMS)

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

/** A module's own condition (a `409` state conflict, a business-rule `403` or `422`), with a module code. */
public class ModuleException(
    type: ErrorType,
    detail: String? = null,
    arguments: Map<String, Any?> = emptyMap(),
) : EolentException(type, detail, arguments = arguments) {
    init {
        require(!type.code.isPlatform) { "Module conditions use a module code, not ${type.code}." }
        require(type.status in HttpStatuses.MODULE_CODES && type.status != HttpStatuses.BAD_REQUEST) {
            "A module condition is 403, 409 or 422, not ${type.status}."
        }
    }
}

/**
 * `403 Eolent.PermissionNotHeld` (hub ADR 0011): the caller may call the operation but asks it to give permissions it
 * does not hold. One item per such permission, with the permission's name as the detail.
 */
public class PermissionNotHeldException(
    items: List<ValidationItem>,
) : EolentException(PlatformErrors.PERMISSION_NOT_HELD) {
    init {
        require(items.isNotEmpty()) { "A PermissionNotHeld error names at least one permission." }
    }

    public val items: List<ValidationItem> = items.toList()
}
