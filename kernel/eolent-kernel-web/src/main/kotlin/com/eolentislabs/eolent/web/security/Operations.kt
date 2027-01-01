package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.PermissionScope
import com.eolentislabs.eolent.kernel.manifest.ManifestOperation
import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import com.eolentislabs.eolent.web.api.EolentBulk
import org.springframework.http.server.PathContainer
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo
import org.springframework.web.util.pattern.PathPatternParser

/**
 * Marks a handler method as the operation [id] of a module manifest. Its permission, feature and tenancy come from the
 * manifest, the one source of truth; the method's HTTP method and path must be the manifest's, which is checked at
 * startup. [authenticated] marks an operation that needs a caller but no permission, such as the access endpoint.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@MustBeDocumented
public annotation class EolentOperation(
    val id: String,
    val authenticated: Boolean = false,
    /** The operation accepts `Idempotency-Key` (hub `spec/api-conventions.md` section 7). */
    val idempotent: Boolean = false,
    /**
     * The operation changes a versioned resource and requires `If-Match` (hub `spec/api-conventions.md` section 7): its
     * description declares the header as required, with the `412` and `428` answers. The handler checks it with
     * [com.eolentislabs.eolent.web.api.Versions.requireIfMatch].
     */
    val ifMatch: Boolean = false,
    /** Permissions the caller needs beside the manifest's, checked with it before the body is read (an import: create). */
    val alsoRequires: Array<String> = [],
    /**
     * With [idempotent]: a request whose body has `"dryRun": true` has no side effect, and its `Idempotency-Key` is
     * ignored (hub `spec/import.md` section 7).
     */
    val dryRunUnkeyed: Boolean = false,
)

/** What an operation requires, from its manifest entry (hub `spec/api-conventions.md` section 6). */
public class OperationRequirements(
    public val operationId: String,
    /** The manifest name of the module that declares the operation: its tag in the description. */
    public val module: String,
    public val tenancy: Tenancy,
    public val permission: PermissionName?,
    public val feature: FeatureName?,
    authenticated: Boolean,
    /** The operation accepts `Idempotency-Key`. */
    public val idempotent: Boolean = false,
    /** The operation requires `If-Match`. */
    public val ifMatch: Boolean = false,
    /** Only a host principal can call it: it uses no tenant and its permission is a host permission. */
    public val hostOnly: Boolean = false,
    /** See [EolentOperation.alsoRequires]. */
    public val alsoRequires: List<PermissionName> = emptyList(),
    /** See [EolentOperation.dryRunUnkeyed]. */
    public val dryRunUnkeyed: Boolean = false,
) {
    /** True when the operation answers `401` without a caller. */
    public val needsCaller: Boolean = authenticated || permission != null || feature != null
}

/** The operations of the installed modules, by `operationId`, and the check that the handlers match them. */
public class OperationRegistry(
    private val modules: ModuleSet,
) {
    /** The ids of the operations marked idempotent among [handlers]. */
    public fun idempotent(handlers: Collection<HandlerMethod>): List<String> =
        handlers.mapNotNull { method -> method.getMethodAnnotation(EolentOperation::class.java)?.takeIf { it.idempotent }?.id }

    private val byId: Map<String, ManifestOperation> = modules.manifests.flatMap { it.operations }.associateBy { it.operationId }
    private val moduleOf: Map<String, String> = modules.manifests.flatMap { m -> m.operations.map { it.operationId to m.name } }.toMap()

    private val declared: Set<String> =
        modules.permissions.all
            .map { it.name.toString() }
            .toSet()

    private val hostPermissions: Set<String> =
        modules.permissions.all
            .filter { it.scope == PermissionScope.HOST }
            .map { it.name.toString() }
            .toSet()

    /** The operations only a host principal can call; a `single` deployment does not offer them. */
    public val hostOnly: Set<String> =
        byId.values
            .filter { it.tenancy == ManifestTenancy.NONE && it.permission in hostPermissions }
            .map { it.operationId }
            .toSet()

    init {
        // The manifest checks of the kernel refuse this already; repeated here so the request filter never meets it.
        val gated = byId.values.filter { it.feature != null && it.tenancy == ManifestTenancy.NONE }.map { it.operationId }
        require(gated.isEmpty()) { "A feature gate belongs on tenantScoped operations only (spec/api-conventions.md section 6): $gated" }
    }

    /** The requirements of the handler [method], or null when it is not marked with [EolentOperation]. */
    public fun requirementsOf(method: HandlerMethod): OperationRequirements? {
        val annotation = method.getMethodAnnotation(EolentOperation::class.java) ?: return null
        val operation = checkNotNull(byId[annotation.id]) { "No installed module declares the operation ${annotation.id}." }
        return OperationRequirements(
            operation.operationId,
            moduleOf.getValue(operation.operationId),
            if (operation.tenancy == ManifestTenancy.NONE) Tenancy.NONE else Tenancy.TENANT_SCOPED,
            operation.permission?.let(::PermissionName),
            operation.feature?.let(::FeatureName),
            annotation.authenticated,
            annotation.idempotent,
            annotation.ifMatch,
            operation.operationId in hostOnly,
            annotation.alsoRequires.map(::PermissionName),
            annotation.dryRunUnkeyed,
        )
    }

    /**
     * The problems of the handler methods: one marked with [EolentOperation] whose id no manifest declares, or whose method
     * or path is not the manifest's, and one that answers a manifest operation's method and path without the mark. Empty
     * when there are none. A manifest operation with no handler is not a problem here: it answers 404.
     */
    public fun problems(handlers: Map<RequestMappingInfo, HandlerMethod>): List<String> {
        val marked = handlers.filterValues { it.hasMethodAnnotation(EolentOperation::class.java) }
        val unmarked = handlers - marked.keys
        val served = marked.values.mapNotNull { it.getMethodAnnotation(EolentOperation::class.java)?.id }.toSet()
        return marked.mapNotNull { (info, method) -> markedProblem(info, method) } +
            unmarked.mapNotNull { (info, method) -> unmarkedProblem(info, method, served) }
    }

    private fun markedProblem(
        info: RequestMappingInfo,
        method: HandlerMethod,
    ): String? {
        val annotation = method.getMethodAnnotation(EolentOperation::class.java) ?: return null
        val operation = byId[annotation.id] ?: return "$method is the operation ${annotation.id}, which no installed module declares"
        val methods = info.methodsCondition.methods.map { it.name }
        return when {
            methods != listOf(operation.method) -> {
                "$method answers $methods, but ${operation.operationId} is ${operation.method}"
            }

            operation.path !in info.patternValues -> {
                "$method answers ${info.patternValues}, but ${operation.operationId} is ${operation.path}"
            }

            else -> {
                annotation.alsoRequires
                    .firstOrNull { it !in declared }
                    ?.let { "$method also requires the permission $it, which no installed module declares" }
                    ?: bulkProblem(method, annotation, operation)
            }
        }
    }

    // An operation over many records (hub spec/many-rows.md): what each request checks again, said at start.
    private fun bulkProblem(
        method: HandlerMethod,
        annotation: EolentOperation,
        operation: ManifestOperation,
    ): String? {
        if (!method.hasMethodAnnotation(EolentBulk::class.java)) return null
        val entities = modules.find(moduleOf.getValue(operation.operationId))?.entities.orEmpty()
        return when {
            BULK_SUFFIXES.none(operation.operationId::endsWith) -> {
                "$method is marked @EolentBulk, but ${operation.operationId} does not end with one of $BULK_SUFFIXES"
            }

            annotation.alsoRequires.isEmpty() -> {
                "$method is an operation over many records and names no permission of the operation for one record in alsoRequires"
            }

            entities.none { it.name == operation.entity && it.bulk } -> {
                "$method is an operation over many records, but its entity ${operation.entity} does not declare bulk"
            }

            else -> {
                null
            }
        }
    }

    // An unmarked handler must not answer a manifest operation: unmarked, it would run with no checks. It answers one when
    // its mapping is the operation's own, or, while no marked handler serves the operation, when its pattern matches the
    // operation's path (a /widgets/{id} handler answers /widgets/export).
    private fun unmarkedProblem(
        info: RequestMappingInfo,
        method: HandlerMethod,
        served: Set<String>,
    ): String? {
        val methods = info.methodsCondition.methods.map { it.name }
        val patterns = info.patternValues.map(PathPatternParser.defaultInstance::parse)
        val answered =
            byId.values.firstOrNull { operation ->
                // A mapping with no method answers every method.
                val sameMethod = methods.isEmpty() || operation.method in methods
                val samePath = operation.path in info.patternValues
                val matchesPath =
                    operation.operationId !in served && patterns.any { it.matches(PathContainer.parsePath(sample(operation.path))) }
                sameMethod && (samePath || matchesPath)
            } ?: return null
        return "$method answers ${answered.method} ${answered.path}, the operation ${answered.operationId}, " +
            "but is not marked @EolentOperation"
    }

    // A request path for an operation path: each {variable} becomes a value, so a pattern can be matched against it.
    private fun sample(path: String): String = path.replace(Regex("\\{[^}]+}"), "eolent-sample")

    private companion object {
        val BULK_SUFFIXES = listOf("DeleteMany", "ChangeMany", "RestoreMany")
    }
}
