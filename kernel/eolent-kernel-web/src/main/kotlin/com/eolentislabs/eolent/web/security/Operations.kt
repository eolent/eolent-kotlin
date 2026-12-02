package com.eolentislabs.eolent.web.security

import com.eolentislabs.eolent.kernel.access.FeatureName
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.manifest.ManifestOperation
import com.eolentislabs.eolent.kernel.manifest.ManifestTenancy
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.Tenancy
import org.springframework.web.method.HandlerMethod
import org.springframework.web.servlet.mvc.method.RequestMappingInfo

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
)

/** What an operation requires, from its manifest entry (hub `spec/api-conventions.md` section 6). */
public class OperationRequirements(
    public val operationId: String,
    public val tenancy: Tenancy,
    public val permission: PermissionName?,
    public val feature: FeatureName?,
    authenticated: Boolean,
) {
    /** True when the operation answers `401` without a caller. */
    public val needsCaller: Boolean = authenticated || permission != null || feature != null
}

/** The operations of the installed modules, by `operationId`, and the check that the handlers match them. */
public class OperationRegistry(
    modules: ModuleSet,
) {
    private val byId: Map<String, ManifestOperation> = modules.manifests.flatMap { it.operations }.associateBy { it.operationId }

    /** The requirements of the handler [method], or null when it is not marked with [EolentOperation]. */
    public fun requirementsOf(method: HandlerMethod): OperationRequirements? {
        val annotation = method.getMethodAnnotation(EolentOperation::class.java) ?: return null
        val operation = checkNotNull(byId[annotation.id]) { "No installed module declares the operation ${annotation.id}." }
        return OperationRequirements(
            operation.operationId,
            if (operation.tenancy == ManifestTenancy.NONE) Tenancy.NONE else Tenancy.TENANT_SCOPED,
            operation.permission?.let(::PermissionName),
            operation.feature?.let(::FeatureName),
            annotation.authenticated,
        )
    }

    /**
     * The problems of the handler methods: one marked with [EolentOperation] whose id no manifest declares, or whose method
     * or path is not the manifest's, and one that answers a manifest operation's method and path without the mark. Empty
     * when there are none. A manifest operation with no handler is not a problem here: it answers 404.
     */
    public fun problems(handlers: Map<RequestMappingInfo, HandlerMethod>): List<String> =
        handlers.mapNotNull { (info, method) ->
            val methods = info.methodsCondition.methods.map { it.name }
            val paths = info.patternValues
            val annotation =
                method.getMethodAnnotation(EolentOperation::class.java)
                    // A handler that answers a manifest operation must say so: unmarked, it would run with no checks.
                    ?: return@mapNotNull byId.values
                        // A mapping with no method answers every method.
                        .firstOrNull { (methods.isEmpty() || it.method in methods) && it.path in paths }
                        ?.let {
                            "$method answers ${it.method} ${it.path}, the operation ${it.operationId}, but is not marked @EolentOperation"
                        }
            val operation =
                byId[annotation.id] ?: return@mapNotNull "$method is the operation ${annotation.id}, which no installed module declares"
            when {
                methods != listOf(operation.method) -> "$method answers $methods, but ${operation.operationId} is ${operation.method}"
                operation.path !in paths -> "$method answers $paths, but ${operation.operationId} is ${operation.path}"
                else -> null
            }
        }
}
