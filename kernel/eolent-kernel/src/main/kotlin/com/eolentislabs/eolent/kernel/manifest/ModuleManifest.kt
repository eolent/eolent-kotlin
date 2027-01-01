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
import java.time.Duration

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
    val jobs: List<ManifestJob> = emptyList(),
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
                permission.heldByEveryone,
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
    /** The module works without it: it may be missing; when installed, its range and order hold (hub ADR 0023). */
    val optional: Boolean = false,
)

public data class ManifestPermission(
    val name: String,
    val displayName: String? = null,
    val description: String? = null,
    val parent: String? = null,
    val scope: Scope = Scope.TENANT,
    /** Held by every active user of the tenant through the Everyone role (hub ADR 0038); the checks allow it for the spec's list only. */
    val heldByEveryone: Boolean = false,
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
    public enum class ValueType {
        BOOLEAN,
        INTEGER,
        NUMBER,
        STRING,

        /** A string stored encrypted and never returned by an API (hub ADR 0020). */
        SECRET,
    }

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
    /** Shows each person only the rows that are theirs (hub spec/record-access.md); null for an entity everybody sees whole. */
    val recordAccess: ManifestRecordAccess? = null,
    /**
     * The manifest says `boundTenant` (hub ADR 0017): every row belongs to the one tenant the deployment binds to the module.
     * [tenancy] is [ManifestTenancy.TENANT_SCOPED] for it, as for its operations; only the checks need to tell it apart.
     */
    val boundTenant: Boolean = false,
    /** Records can be created many at a time from rows (hub spec/import.md). */
    val import: Boolean = false,
    /** A picture among the files of a record can be published at a public address (hub spec/files.md section 8). */
    val publicImages: Boolean = false,
    /** The text properties whose values are also kept in the other content languages (hub spec/content-languages.md). */
    val translatedProperties: List<String> = emptyList(),
    /**
     * The entity is the lines of this entity of the same module, as `Module.Entity` (hub spec/lines.md): written only
     * through its parent, with a list and no other operation.
     */
    val linesOf: String? = null,
    /** A person who may read a record sees its history, who changed it and when (hub spec/history.md). */
    val history: Boolean = false,
    /** Several records are deleted, changed or restored in one request, all or nothing (hub `spec/many-rows.md`). */
    val bulk: Boolean = false,
)

/** The record access of an entity: whose rows a person sees, and the two tenant permissions that lift the rule. */
public data class ManifestRecordAccess(
    val rule: Rule,
    val readAll: String,
    val writeAll: String,
) {
    public enum class Rule { PERSON, DEPARTMENT }
}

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
    /** A refusal that a person may confirm (hub `spec/warnings.md`). */
    val warning: Boolean = false,
    /** Who may confirm the warning: a tenant permission of the module; null means whoever may run the operation. */
    val permission: String? = null,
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

/**
 * A background job (hub `spec/jobs.md` section 2): work the platform runs on a [schedule] or when a person or the
 * module's code starts it.
 */
public data class ManifestJob(
    /** PascalCase segments with the module prefix; the job's identifier in the API, in runs and in audit entries. */
    val name: String,
    val tenancy: Tenancy,
    val displayName: String? = null,
    val description: String? = null,
    /** Without a schedule the job runs only when started. */
    val schedule: Schedule? = null,
    /** One attempt; an attempt that exceeds it is stopped and counts as failed. */
    val timeout: Duration = DEFAULT_TIMEOUT,
    val retry: Retry = Retry(),
    val missedRuns: MissedRuns = MissedRuns.RUN_ONCE,
    /** A permission of the same module that lets a person start the job; without it nobody can. */
    val runPermission: String? = null,
    /** A queued job, which works through the entries the application adds with its changes (hub `spec/jobs.md` section 9). */
    val queue: Boolean = false,
    /** Whether the manifest says `missedRuns`, which a queued job must not. */
    val declaresMissedRuns: Boolean = false,
) {
    /** `host`: once for the deployment; `perTenant`: once per active tenant; `boundTenant`: once, in the bound tenant. */
    public enum class Tenancy(
        public val wireName: String,
    ) {
        HOST("host"),
        PER_TENANT("perTenant"),
        BOUND_TENANT("boundTenant"),
        ;

        public companion object {
            public fun fromWireName(value: String): Tenancy? = entries.firstOrNull { it.wireName == value }
        }
    }

    /** What happens to occurrences that fell while no instance of the application ran. */
    public enum class MissedRuns(
        public val wireName: String,
    ) {
        /** The latest missed occurrence runs once. */
        RUN_ONCE("runOnce"),

        /** None runs. */
        SKIP("skip"),
    }

    public data class Schedule(
        /** Five fields: minute, hour, day of month, month, day of week (`spec/jobs.md` section 3). */
        val cron: String,
        /** An IANA time zone name; the cron fields are read in its local time. */
        val timeZone: String = "UTC",
        /** A working-day calendar: an occurrence on another day is skipped. */
        val calendar: String? = null,
    )

    public data class Retry(
        /** 1 to 20, the first attempt included. */
        val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        /** The wait before attempt n is `backoff × 2^(n−2)`, at most one hour. */
        val backoff: Duration = DEFAULT_BACKOFF,
    )

    public companion object {
        public val DEFAULT_TIMEOUT: Duration = Duration.ofMinutes(10)
        public val DEFAULT_BACKOFF: Duration = Duration.ofMinutes(1)
        public const val DEFAULT_MAX_ATTEMPTS: Int = 3
    }
}
