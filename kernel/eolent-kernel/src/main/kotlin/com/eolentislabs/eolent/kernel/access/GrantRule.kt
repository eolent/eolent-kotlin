package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PermissionNotHeldException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem

/** A permission that a request gives, and where in the request body it came from, if it did. */
public data class GivenPermission(
    val name: PermissionName,
    val location: ProblemLocation = ProblemLocation.Request,
)

/** Checks of operations that give permissions (hub ADR 0011, `spec/permissions.md` section 2). */
public object GrantRule {
    /**
     * A grantor gives only what they hold: refuses with `403 Eolent.PermissionNotHeld`, one item per permission in
     * [given] that is not in [held], before anything changes and all or nothing. Called after the operation's own
     * permission check, which decides a `403 Eolent.Forbidden` first.
     */
    public fun requireHeld(
        held: Set<PermissionName>,
        given: Collection<GivenPermission>,
    ) {
        val missing = given.filter { it.name !in held }.distinctBy { it.name }
        if (missing.isNotEmpty()) {
            throw PermissionNotHeldException(
                missing.map { ValidationItem(PlatformErrors.PERMISSION_NOT_HELD.code, it.location, it.name.value) },
            )
        }
    }

    /**
     * A tenant role may receive only declared permissions of scope `tenant`: anything else is
     * `400 Eolent.Validation` with an `Eolent.Validation.UnknownValue` item (section 2, host permissions).
     */
    public fun requireTenantPermissions(
        catalog: PermissionCatalog,
        given: Collection<GivenPermission>,
    ) {
        val invalid =
            given.filter { it.name !in catalog || catalog.definitionOf(it.name).scope != PermissionScope.TENANT }
        if (invalid.isNotEmpty()) {
            throw ValidationException(invalid.map { ValidationItem(UNKNOWN_VALUE, it.location, it.name.value) })
        }
    }

    private val UNKNOWN_VALUE: ErrorCode = PlatformErrors.Items.UNKNOWN_VALUE
}
