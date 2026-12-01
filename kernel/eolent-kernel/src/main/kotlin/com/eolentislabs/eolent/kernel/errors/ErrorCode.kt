package com.eolentislabs.eolent.kernel.errors

/**
 * A stable, machine-readable error code (hub `spec/error-format.md` section 3): dotted segments of PascalCase ASCII
 * letters and digits, each starting with a letter. Platform codes use the `Eolent` namespace; module codes start with
 * the module's PascalCase name and have at least two segments.
 */
@JvmInline
public value class ErrorCode(
    public val value: String,
) {
    init {
        require(PATTERN.matches(value)) { "'$value' is not an error code: dotted PascalCase segments, at least two." }
    }

    /** True for a code of the `Eolent` platform namespace. */
    public val isPlatform: Boolean get() = value.substringBefore('.') == PLATFORM_PREFIX

    override fun toString(): String = value

    public companion object {
        public const val PLATFORM_PREFIX: String = "Eolent"
        private val PATTERN = Regex("^[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)+$")

        /** A module code: [module] is the module's PascalCase prefix; it can never be `Eolent`. */
        public fun module(
            module: String,
            vararg rest: String,
        ): ErrorCode {
            require(module != PLATFORM_PREFIX) { "No module may use the prefix $PLATFORM_PREFIX." }
            require(rest.isNotEmpty()) { "A module code has at least one segment after the module name." }
            return ErrorCode((listOf(module) + rest).joinToString("."))
        }
    }
}

/** A code together with the one HTTP status it maps to (section 3: one condition, one status). */
public data class ErrorType(
    val code: ErrorCode,
    val status: Int,
) {
    init {
        require(status in HttpStatuses.ERRORS) { "An error status is 4xx or 5xx, not $status." }
    }
}
