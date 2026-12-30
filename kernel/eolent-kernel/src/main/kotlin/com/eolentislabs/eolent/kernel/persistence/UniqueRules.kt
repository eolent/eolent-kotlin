package com.eolentislabs.eolent.kernel.persistence

/**
 * What the data layer knows of the unique rules of the database, for the answer to a violation that no code of the module
 * takes (`409 Eolent.Duplicate`, hub `spec/error-format.md` section 4a). The data layer provides it; without it the
 * answer names no property.
 */
public interface UniqueRules {
    /** The typed error when [failure] or one of its causes is a unique violation; otherwise null. */
    public fun read(failure: Throwable): UniqueViolationException?

    /** The rule [violation] broke, or null when it is not known. */
    public fun ruleOf(violation: UniqueViolationException): UniqueRule?
}

/** A unique index or constraint as the data layer knows it. */
public data class UniqueRule(
    /** The names of the properties of the rule without the tenant; null when not every column of it is a property. */
    val properties: List<String>?,
    /**
     * True for a rule of tenant data that does not include the tenant, in a deployment with several tenants: it would
     * speak of another tenant's record, so it is a fault of the module and is answered as any other failure.
     */
    val acrossTenants: Boolean,
)
