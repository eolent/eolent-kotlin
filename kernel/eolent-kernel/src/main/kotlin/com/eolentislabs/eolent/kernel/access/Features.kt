package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException

/** The manifest `valueType` of a feature. */
public enum class FeatureValueType { BOOLEAN, INTEGER, STRING }

/** A feature's value; its type is one of [FeatureValueType]. */
public sealed interface FeatureValue {
    public val type: FeatureValueType

    public data class Bool(
        val value: Boolean,
    ) : FeatureValue {
        override val type: FeatureValueType get() = FeatureValueType.BOOLEAN
    }

    public data class Integer(
        val value: Long,
    ) : FeatureValue {
        override val type: FeatureValueType get() = FeatureValueType.INTEGER
    }

    public data class Text(
        val value: String,
    ) : FeatureValue {
        override val type: FeatureValueType get() = FeatureValueType.STRING
    }

    public companion object {
        /** `false`, `0` and the empty string: the value when neither an override nor a default is set (section 3). */
        public fun fallback(type: FeatureValueType): FeatureValue =
            when (type) {
                FeatureValueType.BOOLEAN -> Bool(false)
                FeatureValueType.INTEGER -> Integer(0)
                FeatureValueType.STRING -> Text("")
            }
    }
}

/** A feature as a module's manifest declares it. */
public data class FeatureDefinition(
    val name: FeatureName,
    val valueType: FeatureValueType,
    val default: FeatureValue? = null,
) {
    init {
        require(default == null || default.type == valueType) { "The default of $name is not a $valueType." }
    }
}

/** Every feature the installed modules declare, and how a tenant's value is found (hub `spec/permissions.md` section 3). */
public class FeatureCatalog(
    definitions: Collection<FeatureDefinition>,
) {
    private val byName: Map<FeatureName, FeatureDefinition> = definitions.associateBy { it.name }

    init {
        require(byName.size == definitions.size) { "A feature is declared twice." }
    }

    public val all: Collection<FeatureDefinition> get() = byName.values

    /** The tenant's [override] if set, otherwise the manifest default, otherwise the type's fallback. */
    public fun valueOf(
        name: FeatureName,
        override: FeatureValue?,
    ): FeatureValue {
        val definition = byName[name] ?: throw IllegalArgumentException("The feature $name is not declared.")
        require(override == null || override.type == definition.valueType) { "The override of $name is not a ${definition.valueType}." }
        return override ?: definition.default ?: FeatureValue.fallback(definition.valueType)
    }

    /** The effective value of every declared feature for a tenant with these [overrides]: the access endpoint's `features`. */
    public fun effective(overrides: Map<FeatureName, FeatureValue>): Map<FeatureName, FeatureValue> =
        byName.keys.sorted().associateWith { valueOf(it, overrides[it]) }

    /**
     * The `x-eolent-feature` gate: refuses with `403 Eolent.FeatureDisabled` when the boolean feature [name] is off.
     * Only boolean features gate operations; other types are checked in the module's own code.
     */
    public fun requireEnabled(
        name: FeatureName,
        override: FeatureValue?,
    ) {
        val value = valueOf(name, override)
        require(value is FeatureValue.Bool) { "Only a boolean feature gates an operation; $name is ${value.type}." }
        if (!value.value) throw PlatformException(PlatformErrors.FEATURE_DISABLED)
    }
}
