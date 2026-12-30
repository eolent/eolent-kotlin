package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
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

    /**
     * Whether the current tenant has an active department with this id (a caller who holds `writeAll` may name any).
     * The default is `false`, so an implementation that does not answer refuses every department a caller names
     * explicitly, even with `writeAll`: it fails closed. An implementation of the department rule must override it.
     */
    public fun isActive(departmentId: UUID): Boolean = false

    public companion object {
        /** No departments: the default until the identity module brings them. */
        public val NONE: DepartmentMembership = DepartmentMembership { emptySet() }
    }
}

/** A department found by its name. */
public data class NamedDepartment(
    val id: UUID,
    val name: String,
)

/**
 * Finds departments by name, for input that carries names and not ids (an import). The identity module provides it;
 * without it no name is known.
 */
public fun interface DepartmentNames {
    /**
     * The active departments of the current tenant whose name is one of [names], compared trimmed and without case; with
     * [among] only those with one of these ids. One question to the database for all the names. Who may name which
     * department is the caller's to say, through [among].
     */
    public fun findActive(
        names: List<String>,
        among: Set<UUID>?,
    ): List<NamedDepartment>

    public companion object {
        /** No departments: an application without the identity module. */
        public val NONE: DepartmentNames = DepartmentNames { _, _ -> emptyList() }
    }
}

/**
 * What a use case asks before it stores the owner of a record of an entity with the rule `department` (hub
 * `spec/record-access.md` section 4); the refusals are the contract's.
 */
public object RecordOwnership {
    private fun refusal(code: ErrorCode) = ValidationException(listOf(ValidationItem(code, ProblemLocation.Pointer("/departmentId"))))

    /**
     * The department of a new record: the one [requested] when the caller may name it (an active department it belongs to,
     * any active one with [writeAll]), else the only one the caller belongs to. A department the caller may not name is the
     * same answer as one that does not exist (`UnknownValue`); naming none with no department or with several is `Required`.
     */
    public fun chooseDepartment(
        departments: DepartmentMembership,
        writeAll: String,
        requested: UUID?,
    ): UUID {
        val scope = RecordScopes.current
        if (requested == null) {
            return scope?.departmentIds?.singleOrNull() ?: throw refusal(PlatformErrors.Items.REQUIRED)
        }
        val may = scope != null && (scope.holds(writeAll) || requested in scope.departmentIds)
        if (!may || !departments.isActive(requested)) throw refusal(PlatformErrors.Items.UNKNOWN_VALUE)
        return requested
    }

    /**
     * The department of a record that a change names: [target] ([current] when it is the same, which needs nothing). Giving a
     * record to another department needs [writeAll] (403 without it) and an active department (the refusal of a create).
     */
    @Suppress("ThrowsCount")
    public fun giveAway(
        departments: DepartmentMembership,
        writeAll: String,
        current: UUID?,
        target: UUID?,
    ): UUID {
        if (target == null) throw refusal(PlatformErrors.Items.REQUIRED)
        if (target == current) return target
        if (RecordScopes.current?.holds(writeAll) != true) throw PlatformException(PlatformErrors.FORBIDDEN)
        if (!departments.isActive(target)) throw refusal(PlatformErrors.Items.UNKNOWN_VALUE)
        return target
    }
}
