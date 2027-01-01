package com.eolentislabs.eolent.kernel.manifest

/**
 * What a manifest with `bulk` must say (hub `spec/many-rows.md` section 1): a delete or an update of one record, the
 * permissions of many, the collection actions under them, and a high risk for an agent tool that deletes many.
 */
internal class BulkChecks(
    private val manifest: ModuleManifest,
    private val tenantPermissions: Set<String>,
    private val problems: MutableList<String>,
) {
    fun run() {
        manifest.entities.filter { it.bulk }.forEach(::check)
        manifest.agentTools
            .filter { tool -> tool.risk != ManifestAgentTool.Risk.HIGH && deletesMany(tool.operation) }
            .forEach { problems += "agent tool \"${it.operation}\" deletes data and must have risk \"high\"" }
    }

    private fun deletesMany(operationId: String): Boolean =
        manifest.operations.any { it.operationId == operationId && it.path.endsWith("/actions/$DELETE_MANY") }

    private fun check(entity: ManifestEntity) {
        val own = manifest.operations.filter { it.entity == entity.name }

        fun single(method: String) = own.any { it.method == method && it.path.endsWith('}') }

        fun declared(suffix: String) = tenantPermissions.any { it.startsWith(manifest.pascalName + ".") && it.endsWith(suffix) }
        if (own.isEmpty()) {
            // The operations are not written yet: only the permissions can be asked for.
            if (!declared(".DeleteMany") && !declared(".ChangeMany")) {
                problems += "entity \"${entity.name}\" has bulk but the module declares no DeleteMany or ChangeMany permission"
            }
            return
        }
        val needed = listOfNotNull(".DeleteMany".takeIf { single("DELETE") }, ".ChangeMany".takeIf { single("PATCH") })
        if (needed.isEmpty()) problems += "entity \"${entity.name}\" has bulk but neither a delete nor an update"
        needed.filterNot(::declared).forEach {
            problems += "entity \"${entity.name}\" has bulk but the module declares no tenant permission " +
                "\"${manifest.pascalName}.<Plural>$it\""
        }
        own.forEach { checkAction(entity, it) }
    }

    private fun checkAction(
        entity: ManifestEntity,
        operation: ManifestOperation,
    ) {
        val action = operation.path.substringAfterLast("/actions/", "")
        val suffix = PERMISSIONS[action] ?: return
        if (operation.permission?.endsWith(suffix) != true) {
            problems += "operation \"${operation.operationId}\" needs the entity's ${suffix.drop(1)} permission"
        }
        if (action == "restore-many" && !entity.softDelete) {
            problems += "operation \"${operation.operationId}\": only an entity with soft delete restores"
        }
    }

    private companion object {
        const val DELETE_MANY = "delete-many"
        val PERMISSIONS = mapOf(DELETE_MANY to ".DeleteMany", "change-many" to ".ChangeMany", "restore-many" to ".DeleteMany")
    }
}
