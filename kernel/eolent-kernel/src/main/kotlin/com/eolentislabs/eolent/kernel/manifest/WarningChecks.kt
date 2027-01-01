package com.eolentislabs.eolent.kernel.manifest

import com.eolentislabs.eolent.kernel.errors.HttpStatuses

/** The checks of a warning of a manifest (hub `spec/warnings.md`). */
internal object WarningChecks {
    // A warning is a validation item, and who confirms it is a tenant permission of the module (spec/warnings.md).
    fun problem(
        manifest: ModuleManifest,
        error: ManifestError,
    ): String? {
        val permission = error.permission
        if (!error.warning) return permission?.let { "has a permission but is not a warning" }
        val declared = permission?.let { name -> manifest.permissions.firstOrNull { it.name == name } }
        return when {
            error.status != HttpStatuses.BAD_REQUEST -> "is a warning, so its status is 400"
            permission == null -> null
            declared == null -> "names undeclared permission \"$permission\""
            declared.scope != ManifestPermission.Scope.TENANT -> "names permission \"$permission\", which is not of scope tenant"
            else -> null
        }
    }
}
