package com.eolentislabs.eolent.kernel.manifest

/**
 * An entity that declares `import` needs the permission `Module.Plural.Import`, scope `tenant` (hub `spec/import.md`
 * section 1). The manifest does not name the plural; the create operation of the entity does, when the operations are
 * listed.
 */
internal object ImportChecks {
    private const val CREATE = ".Create"
    private const val IMPORT = ".Import"

    fun check(
        manifest: ModuleManifest,
        problems: MutableList<String>,
    ) {
        val tenantPermissions =
            manifest.permissions
                .filter { it.scope == ManifestPermission.Scope.TENANT }
                .map { it.name }
                .toSet()
        val prefix = manifest.pascalName + "."
        for (entity in manifest.entities.filter { it.import }) {
            val expected =
                manifest.operations
                    .filter { it.entity == entity.name && it.operationId.endsWith("Create") }
                    .mapNotNull { it.permission }
                    .firstOrNull { it.endsWith(CREATE) }
                    ?.let { it.removeSuffix(CREATE) + IMPORT }
            val declared =
                if (expected == null) {
                    tenantPermissions.any { it.startsWith(prefix) && it.endsWith(IMPORT) }
                } else {
                    expected in tenantPermissions
                }
            if (!declared) {
                problems +=
                    "entity \"${entity.name}\" declares import but the module declares no tenant permission " +
                    "\"${expected ?: "$prefix<Plural>$IMPORT"}\""
            }
        }
    }
}
