package com.eolentislabs.eolent.kernel.access

import java.util.UUID

/**
 * What a caller may see of the rows of an entity with `recordAccess` (hub `spec/record-access.md`): their own person id,
 * the departments they belong to, and the permissions they hold (each entity names its `readAll` and `writeAll`). [system] is the explicit
 * context of background work: it sees every row.
 */
public data class RecordScope(
    val userId: UUID,
    val departmentIds: Set<UUID> = emptySet(),
    /** The tenant permissions the caller holds: an entity names its own `readAll` and `writeAll` among them. */
    val held: Set<String> = emptySet(),
    val system: Boolean = false,
) {
    public fun holds(permission: String): Boolean = system || permission in held

    public companion object {
        /** The scope of system work: every row, written as the system. */
        public val SYSTEM: RecordScope = RecordScope(UUID(0, 0), emptySet(), emptySet(), system = true)
    }
}

/**
 * The record scope of the current request or task, carried like [com.eolentislabs.eolent.kernel.tenancy.TenantContext]:
 * visible to the code called inside [run]. With none bound, an owned entity matches no row (fail closed); system work says
 * so with [runAsSystem].
 */
public object RecordScopes {
    private val SCOPE: ScopedValue<RecordScope> = ScopedValue.newInstance()

    /** The scope of this call, or null when none is bound. */
    public val current: RecordScope? get() = if (SCOPE.isBound) SCOPE.get() else null

    public fun <T> run(
        scope: RecordScope,
        block: () -> T,
    ): T = ScopedValue.where(SCOPE, scope).call<T, RuntimeException> { block() }

    /** Runs [block] as system work: every row of owned entities is visible and writable. */
    public fun <T> runAsSystem(block: () -> T): T = run(RecordScope.SYSTEM, block)
}

/** The departments of a person, asked once per request when an entity has the department rule (hub ADR 0034). */
public fun interface DepartmentMembership {
    /** The ids of the active departments [userId] belongs to in the current tenant. */
    public fun departmentsOf(userId: UUID): Set<UUID>

    public companion object {
        /** No departments: the default until the identity module brings them. */
        public val NONE: DepartmentMembership = DepartmentMembership { emptySet() }
    }
}
