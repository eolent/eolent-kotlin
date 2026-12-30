package com.eolentislabs.eolent.kernel.manifest

/**
 * An entity that declares `import` needs the permission `Module.Plural.Import`, scope `tenant` (hub `spec/import.md`
 * section 1), and one that declares `publicImages` the permission `Module.Plural.PublishImages` (`spec/files.md` section
 * 8.1). The manifest does not name the plural; the create operation of the entity does, when the operations are listed.
 */
internal object ImportChecks {
    private const val CREATE = ".Create"
    private const val IMPORT = ".Import"
    private const val PUBLISH = ".PublishImages"

    fun check(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        for (entity in manifest.entities) {
            if (entity.import) require(manifest, entity, "import", IMPORT, problems)
            if (entity.publicImages) require(manifest, entity, "publicImages", PUBLISH, problems)
            // Refused, not ignored: its records would be open to writes that the manifest says go through the parent.
            if (entity.linesOf != null) problems += "entity \"${entity.name}\" declares linesOf, which this version does not support"
        }
    }

    private fun require(
        manifest: ModuleManifest,
        entity: ManifestEntity,
        option: String,
        suffix: String,
        problems: MutableList<String>,
    ) {
        val tenantPermissions =
            manifest.permissions
                .filter { it.scope == ManifestPermission.Scope.TENANT }
                .map { it.name }
                .toSet()
        val prefix = manifest.pascalName + "."
        val expected =
            manifest.operations
                .filter { it.entity == entity.name && it.operationId.endsWith("Create") }
                .mapNotNull { it.permission }
                .firstOrNull { it.endsWith(CREATE) }
                ?.let { it.removeSuffix(CREATE) + suffix }
        val declared =
            if (expected == null) {
                tenantPermissions.any { it.startsWith(prefix) && it.endsWith(suffix) }
            } else {
                expected in tenantPermissions
            }
        if (!declared) {
            problems +=
                "entity \"${entity.name}\" declares $option but the module declares no tenant permission " +
                "\"${expected ?: "$prefix<Plural>$suffix"}\""
        }
    }
}
