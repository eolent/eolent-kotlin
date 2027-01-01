package com.eolentislabs.eolent.kernel.manifest

/**
 * The rules of `linesOf` (hub spec/lines.md section 1): a lines entity is part of its parent, so the same module, the same
 * tenancy, one level, one per parent, and only its list.
 */
internal object LinesChecks {
    fun check(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val prefix = manifest.pascalName + "."
        val entities = manifest.entities.associateBy { it.name }
        val linesOfParent = mutableMapOf<String, String>()
        for ((entity, linesOf) in manifest.entities.mapNotNull { entity -> entity.linesOf?.let { entity to it } }) {
            val parent = if (linesOf.startsWith(prefix)) entities[linesOf.removePrefix(prefix)] else null
            if (parent == null) {
                problems += "entity \"${entity.name}\" linesOf \"$linesOf\" must name an entity of this module, as \"$prefix<Entity>\""
                continue
            }
            checkParent(entity, parent, linesOfParent, problems)
            checkOperations(manifest, entity, parent, problems)
        }
    }

    private fun checkParent(
        entity: ManifestEntity,
        parent: ManifestEntity,
        linesOfParent: MutableMap<String, String>,
        problems: MutableList<String>,
    ) {
        if (parent.name == entity.name) {
            problems += "entity \"${entity.name}\" cannot be its own lines"
        } else if (parent.linesOf != null) {
            problems += "entity \"${entity.name}\" is the lines of \"${parent.name}\", which is itself lines: lines have no lines"
        }
        linesOfParent.putIfAbsent(parent.name, entity.name)?.let {
            problems += "entity \"${parent.name}\" has two lines entities, \"$it\" and \"${entity.name}\""
        }
        if (entity.tenancy != parent.tenancy || entity.boundTenant != parent.boundTenant) {
            problems += "entity \"${entity.name}\" must have the tenancy of its parent \"${parent.name}\""
        }
        if (listOf(entity.softDelete, entity.import, entity.history, entity.bulk).any { it } || entity.recordAccess != null) {
            problems += "entity \"${entity.name}\" is lines and cannot declare softDelete, import, history, bulk or recordAccess: " +
                "it takes them from its parent"
        }
    }

    private fun checkOperations(
        manifest: ModuleManifest,
        entity: ManifestEntity,
        parent: ManifestEntity,
        problems: MutableList<String>,
    ) {
        val own = manifest.operations.filter { it.entity == entity.name }
        if (own.size > 1) problems += "entity \"${entity.name}\" is lines and has only its list, not ${own.size} operations"
        val reads =
            manifest.operations
                .filter { it.entity == parent.name && it.method == "GET" }
                .map { it.permission }
                .toSet()
        for (operation in own) {
            if (operation.method != "GET" || '{' in operation.path) {
                problems += "operation \"${operation.operationId}\": lines are written through their parent, " +
                    "\"${entity.name}\" has only its list"
            } else if (operation.permission !in reads) {
                problems += "operation \"${operation.operationId}\" lists lines and needs a permission that reads \"${parent.name}\""
            }
        }
        if (manifest.events.any { it.entity == entity.name && it.direction == ManifestEvent.Direction.PUBLISHES }) {
            problems += "entity \"${entity.name}\" is lines and publishes no events: the events are the parent's"
        }
    }
}
