package com.eolentislabs.eolent.kernel.manifest

import com.eolentislabs.eolent.kernel.access.FeatureDefinition
import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.FeatureValue
import com.eolentislabs.eolent.kernel.access.FeatureValueType
import com.eolentislabs.eolent.kernel.access.PermissionDefinition
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.versioning.SemanticVersion
import java.math.BigDecimal

/**
 * A module manifest (hub `spec/module.schema.json`, draft 0.2) that [ManifestReader] read and checked. Names are kept
 * as the manifest writes them; [permissionDefinitions], [featureDefinitions] and [errorTypes] give the kernel's types,
 * which the checks guarantee can be built. Absent lists are empty, and absent values take the schema's defaults.
 */
public data class ModuleManifest(
    val manifestVersion: String,
    val name: String,
    val version: SemanticVersion,
    val displayName: String? = null,
    val description: String? = null,
    val dependencies: List<ManifestDependency> = emptyList(),
    val permissions: List<ManifestPermission> = emptyList(),
    val features: List<ManifestFeature> = emptyList(),
    val settings: List<ManifestSetting> = emptyList(),
    val entities: List<ManifestEntity> = emptyList(),
    val events: List<ManifestEvent> = emptyList(),
    val operations: List<ManifestOperation> = emptyList(),
    val agentTools: List<ManifestAgentTool> = emptyList(),
    val errors: List<ManifestError> = emptyList(),
    val ui: ManifestUi? = null,
    val localization: ManifestLocalization? = null,
) {
    /** The module name in PascalCase, the prefix of its permissions, features, settings and error codes (ADR 0004). */
    public val pascalName: String get() = ModuleNaming.pascal(name)

    /** The module name in camelCase, the prefix of its operationIds (`spec/api-conventions.md`). */
    public val camelName: String get() = ModuleNaming.camel(name)

    public fun permissionDefinitions(): List<PermissionDefinition> =
        permissions.map { permission ->
            PermissionDefinition(
                PermissionName(permission.name),
                if (permission.scope == ManifestPermission.Scope.HOST) PermissionScope.HOST else PermissionScope.TENANT,
                permission.parent?.let(::PermissionName),
            )
        }

    public fun featureDefinitions(): List<FeatureDefinition> =
        features.map { feature ->
            FeatureDefinition(
                FeatureName(feature.name),
                feature.valueType,
                feature.default?.let { value ->
                    when (value) {
                        is ManifestValue.Bool -> FeatureValue.Bool(value.value)
                        is ManifestValue.Integer -> FeatureValue.Integer(value.value)
                        is ManifestValue.Text -> FeatureValue.Text(value.value)
                        is ManifestValue.Number -> error("Unreachable: ManifestFeature refuses a decimal default.")
                    }
                },
            )
        }

    /** Each declared code with its one status (`spec/error-format.md` section 3). */
    public fun errorTypes(): List<ErrorType> = errors.map { ErrorType(ErrorCode(it.code), it.status) }
}

public data class ManifestDependency(
    val name: String,
    /** A [com.eolentislabs.eolent.kernel.versioning.VersionRange] as text: the reader checks it parses; the module set checks it holds. */
    val versionRange: String? = null,
)

public data class ManifestPermission(
    val name: String,
    val displayName: String? = null,
    val description: String? = null,
    val parent: String? = null,
    val scope: Scope = Scope.TENANT,
) {
    public enum class Scope { TENANT, HOST }
}

/** A value a manifest gives as a default: JSON boolean, integer, other number or string. */
public sealed interface ManifestValue {
    public data class Bool(
        val value: Boolean,
    ) : ManifestValue

    public data class Integer(
        val value: Long,
    ) : ManifestValue

    public data class Number(
        val value: BigDecimal,
    ) : ManifestValue

    public data class Text(
        val value: String,
    ) : ManifestValue
}

public data class ManifestFeature(
    val name: String,
    val valueType: FeatureValueType,
    val displayName: String? = null,
    val description: String? = null,
    val default: ManifestValue? = null,
) {
    init {
        // The schema allows only these for a feature default; a decimal number is never one (spec/module.schema.json).
        require(default !is ManifestValue.Number) {
            "The default of feature $name is a decimal number; a feature default is boolean, integer or string."
        }
    }
}

public data class ManifestSetting(
    val name: String,
    val valueType: ValueType,
    val displayName: String? = null,
    val description: String? = null,
    val default: ManifestValue? = null,
    val scope: Scope = Scope.GLOBAL,
) {
    public enum class ValueType { BOOLEAN, INTEGER, NUMBER, STRING }

    public enum class Scope { GLOBAL, TENANT, USER }
}

/** Manifest `tenancy` of an entity or an operation. */
public enum class ManifestTenancy { NONE, TENANT_SCOPED }

public data class ManifestEntity(
    val name: String,
    val description: String? = null,
    val tenancy: ManifestTenancy = ManifestTenancy.TENANT_SCOPED,
    val softDelete: Boolean = false,
    val auditing: Boolean = true,
    val auditReads: Boolean = false,
    val sensitiveProperties: List<String> = emptyList(),
)

public data class ManifestEvent(
    val name: String,
    val direction: Direction,
    val entity: String? = null,
    val description: String? = null,
    val dataSchema: String? = null,
) {
    public enum class Direction { PUBLISHES, SUBSCRIBES }
}

public data class ManifestOperation(
    val operationId: String,
    val method: String,
    val path: String,
    val description: String? = null,
    val permission: String? = null,
    val feature: String? = null,
    val tenancy: ManifestTenancy = ManifestTenancy.TENANT_SCOPED,
    val entity: String? = null,
)

public data class ManifestAgentTool(
    val operation: String,
    val description: String,
    val risk: Risk,
    val requiresApproval: Boolean = false,
) {
    public enum class Risk { LOW, MEDIUM, HIGH }
}

public data class ManifestError(
    val code: String,
    val status: Int,
    val description: String? = null,
    val arguments: List<String> = emptyList(),
)

public data class ManifestUi(
    val routes: List<Route> = emptyList(),
    val menu: List<MenuItem> = emptyList(),
) {
    public data class Route(
        val path: String,
        val titleKey: String? = null,
        val permission: String? = null,
    )

    public data class MenuItem(
        val key: String,
        val titleKey: String,
        val route: String? = null,
        val permission: String? = null,
        val order: Long? = null,
        val parent: String? = null,
    )
}

public data class ManifestLocalization(
    val defaultCulture: String,
    val resources: List<String> = emptyList(),
)
