package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Department
import java.time.Instant
import java.util.UUID

/** Where a page of the departments starts: after the department created at [createdAt] with [id], in the order of the list. */
public data class DepartmentPosition(
    val createdAt: Instant,
    val id: UUID,
)

/** A page of the departments, and whether more follow. */
public data class DepartmentPage(
    val items: List<Department>,
    val hasMore: Boolean,
)

/**
 * The departments of the current tenant. The tables are tenant-scoped and read with plain SQL, so
 * every statement names the tenant of the scope itself. Writes join the active transaction.
 */
public interface DepartmentStore {
    public fun get(id: UUID): Department?

    /** The department whose name compares equal to [normalizedName]. */
    public fun findByName(normalizedName: String): Department?

    public fun list(
        limit: Int,
        after: DepartmentPosition?,
        ascending: Boolean,
    ): DepartmentPage

    public fun count(): Int

    /** The active departments whose normalized name is one of [normalizedNames]; with [among] only those ids. One query. */
    public fun findActiveByNames(
        normalizedNames: List<String>,
        among: Set<UUID>?,
    ): List<Department>

    /** A name another department of the tenant has is a unique violation of [NAME_CONSTRAINT]. */
    public fun add(department: Department)

    /** Saves [department] if its row still has [expectedVersion]; false when another change came first. */
    public fun update(
        department: Department,
        expectedVersion: String,
    ): Boolean

    public companion object {
        public const val NAME_CONSTRAINT: String = "uq_eolent_identity_department_name"
    }
}

/** Who belongs to the departments of the current tenant. Writes join the active transaction. */
public interface DepartmentMemberStore {
    /** The ids of the users of [departmentId], oldest membership first. */
    public fun memberIds(departmentId: UUID): List<UUID>

    /** Makes [userId] a member; false when it is one already. A concurrent first membership is a unique violation. */
    public fun addMember(
        departmentId: UUID,
        userId: UUID,
        at: Instant,
    ): Boolean

    /** Takes [userId] out; false when it was not a member. */
    public fun removeMember(
        departmentId: UUID,
        userId: UUID,
    ): Boolean

    /** The active departments [userId] belongs to, oldest first. */
    public fun activeDepartmentsOf(userId: UUID): List<Department>
}
