package com.eolentislabs.eolent.kernel.access

/**
 * A permission name (hub `spec/permissions.md` section 1, ADR 0004): PascalCase segments separated by dots, at least
 * two, starting with the module's PascalCase name, by convention `Module.Resource.Action`.
 */
@JvmInline
public value class PermissionName(
    public val value: String,
) : Comparable<PermissionName> {
    init {
        require(DOTTED_PASCAL_CASE.matches(value)) { "'$value' is not a permission name: dotted PascalCase segments, at least two." }
    }

    /** The module the permission belongs to: its first segment. */
    public val module: String get() = value.substringBefore('.')

    override fun compareTo(other: PermissionName): Int = value.compareTo(other.value)

    override fun toString(): String = value
}

/** A feature name: the same grammar as a permission name (hub `spec/permissions.md` section 3). */
@JvmInline
public value class FeatureName(
    public val value: String,
) : Comparable<FeatureName> {
    init {
        require(DOTTED_PASCAL_CASE.matches(value)) { "'$value' is not a feature name: dotted PascalCase segments, at least two." }
    }

    public val module: String get() = value.substringBefore('.')

    override fun compareTo(other: FeatureName): Int = value.compareTo(other.value)

    override fun toString(): String = value
}

private val DOTTED_PASCAL_CASE = Regex("^[A-Z][A-Za-z0-9]*(\\.[A-Z][A-Za-z0-9]*)+$")
