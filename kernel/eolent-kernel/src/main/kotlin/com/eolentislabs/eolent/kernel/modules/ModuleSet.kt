package com.eolentislabs.eolent.kernel.modules

import com.eolentislabs.eolent.kernel.access.FeatureCatalog
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.manifest.ManifestChecks
import com.eolentislabs.eolent.kernel.manifest.ManifestEvent
import com.eolentislabs.eolent.kernel.manifest.ManifestException
import com.eolentislabs.eolent.kernel.manifest.ManifestOptions
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.versioning.VersionRange

/**
 * The checked set of modules of one application, each manifest already read by
 * [com.eolentislabs.eolent.kernel.manifest.ManifestReader]. [of] checks what no single manifest can: that the names
 * modules declare do not clash, that every dependency is installed in a version its range accepts, and that the
 * dependencies have an order. It then builds the catalogs the kernel checks against.
 */
public class ModuleSet private constructor(
    /** The manifests in dependency order: each after the modules it depends on, otherwise in the order given. */
    public val manifests: List<ModuleManifest>,
) {
    private val byName: Map<String, ModuleManifest> = manifests.associateBy { it.name }

    /** Every permission the installed modules declare. */
    public val permissions: PermissionCatalog = PermissionCatalog(manifests.flatMap { it.permissionDefinitions() })

    /** Every feature the installed modules declare. */
    public val features: FeatureCatalog = FeatureCatalog(manifests.flatMap { it.featureDefinitions() })

    /** Every error code the installed modules declare, with its one status. */
    public val errors: ModuleErrors = ModuleErrors(manifests.flatMap { it.errorTypes() })

    public fun find(name: String): ModuleManifest? = byName[name]

    public companion object {
        /** The subject of the [ManifestException] that lists the problems of a set. */
        public const val SUBJECT: String = "The module set"

        /**
         * Checks [manifests] as one application and orders them. Every problem of the set is listed in one
         * [ManifestException], so an operator fixes them all in one run. The checks of each single manifest run again
         * with [options], because a manifest can be built without the reader; for one the reader returned they find
         * nothing new.
         */
        public fun of(
            manifests: List<ModuleManifest>,
            options: ManifestOptions = ManifestOptions(),
        ): ModuleSet {
            val problems = ModuleSetChecks.check(manifests, options)
            if (problems.isNotEmpty()) throw ManifestException(SUBJECT, problems)
            return ModuleSet(order(manifests))
        }

        // Kahn's algorithm, taking the first ready module in the given order each time, so the result is stable.
        // The checks have already refused cycles and missing dependencies.
        private fun order(manifests: List<ModuleManifest>): List<ModuleManifest> {
            val installed = manifests.map { it.name }.toSet()
            val remaining = manifests.toMutableList()
            val placed = mutableSetOf<String>()
            val ordered = mutableListOf<ModuleManifest>()
            while (remaining.isNotEmpty()) {
                // An optional dependency that is not installed orders nothing (hub ADR 0023).
                val next = remaining.first { manifest -> manifest.dependencies.all { it.name in placed || it.name !in installed } }
                remaining -= next
                placed += next.name
                ordered += next
            }
            return ordered
        }
    }
}

/**
 * The error codes the installed modules declare (`spec/error-format.md` section 3: one code, one status). A module
 * throws with the [ErrorType] from here, so the status it answers is the one its manifest declares.
 */
public class ModuleErrors(
    types: Collection<ErrorType>,
) {
    private val byCode: Map<ErrorCode, ErrorType> = types.associateBy { it.code }

    init {
        require(byCode.size == types.size) { "An error code is declared twice." }
    }

    public val all: Collection<ErrorType> get() = byCode.values

    public operator fun contains(code: ErrorCode): Boolean = code in byCode

    /** The declared type of [code]; throws when no installed module declares it. */
    public fun type(code: ErrorCode): ErrorType =
        byCode[code] ?: throw IllegalArgumentException("The error code $code is not declared by any installed module.")
}

/** The rules of a set of manifests, as in eolent-dotnet's module catalog. */
internal object ModuleSetChecks {
    fun check(
        manifests: List<ModuleManifest>,
        options: ManifestOptions,
    ): List<String> {
        val problems = mutableListOf<String>()
        // Duplicates within one module, wrong prefixes and the like: the catalogs would otherwise refuse them with an
        // exception of their own instead of a problem in this list.
        for (manifest in manifests.distinctBy { it.name }) {
            ManifestChecks.check(manifest, options).forEach { problems += "module \"${manifest.name}\": $it" }
        }
        val byName = linkedMapOf<String, ModuleManifest>()
        for (manifest in manifests) {
            if (byName.putIfAbsent(manifest.name, manifest) != null) problems += "module \"${manifest.name}\" is added more than once"
        }
        checkDependencies(manifests, byName, problems)
        checkCycles(byName, problems)
        checkPrefixes(byName.values, problems)
        checkUnique(byName.values, problems)
        return problems
    }

    private fun checkDependencies(
        manifests: List<ModuleManifest>,
        byName: Map<String, ModuleManifest>,
        problems: MutableList<String>,
    ) {
        for (manifest in manifests.distinctBy { it.name }) {
            for (dependency in manifest.dependencies) {
                val target = byName[dependency.name]
                val text = dependency.versionRange
                val range = text?.let(VersionRange::parseOrNull)
                when {
                    dependency.name == manifest.name -> {
                        problems += "module \"${manifest.name}\" depends on itself"
                    }

                    // An optional dependency may be missing; when it is installed its range holds as for any (hub ADR 0023).
                    target == null && dependency.optional -> {}

                    target == null -> {
                        problems += "module \"${manifest.name}\" depends on \"${dependency.name}\", which is not installed"
                    }

                    // The reader refuses a range it cannot parse; a manifest built by hand may still carry one.
                    text != null && range == null -> {
                        problems +=
                            "module \"${manifest.name}\" has the dependency range \"$text\", which is not one"
                    }

                    text != null && range != null && !range.isSatisfiedBy(target.version) -> {
                        problems += unsatisfied(manifest, text, target, range)
                    }
                }
            }
        }
    }

    private fun unsatisfied(
        manifest: ModuleManifest,
        text: String,
        target: ModuleManifest,
        range: VersionRange,
    ): String {
        val hint =
            if (target.version.isPreRelease && !range.hasPreReleaseBound) {
                " (a pre-release below a release bound needs a pre-release bound, for example >=0.1.0-alpha.0)"
            } else {
                ""
            }
        return "module \"${manifest.name}\" needs \"${target.name}\" $text, but version ${target.version} is installed$hint"
    }

    // Modules that wait for each other forever. A dependency that is not installed is reported above and ignored here.
    private fun checkCycles(
        byName: Map<String, ModuleManifest>,
        problems: MutableList<String>,
    ) {
        val waiting = byName.values.toMutableList()
        val done = mutableSetOf<String>()
        while (true) {
            val ready =
                waiting.filter { manifest ->
                    manifest.dependencies.all { it.name in done || it.name == manifest.name || it.name !in byName }
                }
            if (ready.isEmpty()) break
            waiting -= ready.toSet()
            ready.forEach { done += it.name }
        }
        if (waiting.isNotEmpty()) {
            problems += "modules depend on each other in a cycle (or on one that does): ${waiting.joinToString { "\"${it.name}\"" }}"
        }
    }

    // The camelCase prefix of operationIds and the PascalCase prefix of names are not injective (user-admin and
    // user.admin give userAdmin; a-1 and a1 give A1), so two modules that share one cannot be installed together
    // (spec/api-conventions.md section 1).
    private fun checkPrefixes(
        manifests: Collection<ModuleManifest>,
        problems: MutableList<String>,
    ) {
        for ((kind, prefix) in listOf<Pair<String, (ModuleManifest) -> String>>(
            "camelCase" to { it.camelName },
            "PascalCase" to { it.pascalName },
        )) {
            manifests.groupBy(prefix).filterValues { it.size > 1 }.forEach { (value, clash) ->
                problems += "modules ${clash.joinToString(" and ") { "\"${it.name}\"" }} have the same $kind prefix \"$value\""
            }
        }
    }

    // A name one module declares must not appear in another.
    private fun checkUnique(
        manifests: Collection<ModuleManifest>,
        problems: MutableList<String>,
    ) {
        val kinds: List<Pair<String, (ModuleManifest) -> List<String>>> =
            listOf(
                "permission" to { m -> m.permissions.map { it.name } },
                "feature" to { m -> m.features.map { it.name } },
                "setting" to { m -> m.settings.map { it.name } },
                "error code" to { m -> m.errors.map { it.code } },
                "operationId" to { m -> m.operations.map { it.operationId } },
                "method and path" to { m -> m.operations.map { "${it.method} ${it.path}" } },
                "published event" to { m -> m.events.filter { it.direction == ManifestEvent.Direction.PUBLISHES }.map { it.name } },
            )
        for ((kind, select) in kinds) {
            val owner = mutableMapOf<String, String>()
            for (manifest in manifests) {
                // A repeat within one module is reported by that module's own checks above.
                for (name in select(manifest).distinct()) {
                    val first = owner.putIfAbsent(name, manifest.name)
                    if (first != null) problems += "$kind \"$name\" is declared by both \"$first\" and \"${manifest.name}\""
                }
            }
        }
    }
}
