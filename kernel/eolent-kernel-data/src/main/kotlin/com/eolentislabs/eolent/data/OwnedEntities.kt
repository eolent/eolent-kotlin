package com.eolentislabs.eolent.data

import com.eolentislabs.eolent.kernel.access.RecordScope
import com.eolentislabs.eolent.kernel.access.RecordScopes
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import jakarta.persistence.Column
import jakarta.persistence.MappedSuperclass
import jakarta.persistence.PostLoad
import jakarta.persistence.PrePersist
import jakarta.persistence.PreRemove
import jakarta.persistence.PreUpdate
import jakarta.persistence.Transient
import org.hibernate.annotations.FilterDef
import org.hibernate.annotations.ParamDef
import java.util.UUID
import java.util.function.Supplier

/** The names of the filters an owned entity class enables with its own condition (see [PersonOwnedEntity]). */
public object OwnedFilters {
    public const val PERSON: String = "eolentOwnerPerson"
    public const val DEPARTMENT: String = "eolentOwnerDepartment"
}

internal object OwnedColumn {
    /** What no row has: the owner and departments of a scope that is missing, so that nothing matches. */
    val NOBODY: UUID = UUID(0, 0)
}

/** Resolves the filter parameters from the current [RecordScope]; with none bound they match no row. */
public class SystemParameter : Supplier<Boolean> {
    override fun get(): Boolean = RecordScopes.current?.system ?: false
}

public class HeldParameter : Supplier<Collection<String>> {
    override fun get(): Collection<String> = RecordScopes.current?.held?.takeIf { it.isNotEmpty() } ?: listOf("")
}

public class OwnerUserParameter : Supplier<UUID> {
    override fun get(): UUID = RecordScopes.current?.userId ?: OwnedColumn.NOBODY
}

public class DepartmentsParameter : Supplier<Collection<UUID>> {
    override fun get(): Collection<UUID> = RecordScopes.current?.departmentIds?.takeIf { it.isNotEmpty() } ?: listOf(OwnedColumn.NOBODY)
}

/**
 * The base of a tenant-scoped entity whose rows belong to a person (manifest `recordAccess.rule` `person`, hub
 * `spec/record-access.md`). The entity class adds the filter with its own `readAll` permission, because that name is
 * the entity's: `@Filter(name = OwnedFilters.PERSON, condition = "(:system = true or 'Module.Entity.ReadAll' in (:held) or
 * owner_user_id = :userId)")`, which `eolent entity add --owned` writes.
 * Every statement Hibernate generates is confined to the rows of the caller unless the scope holds
 * `readAll`; a row that is not visible is simply not found, so the answer is `404`. A new row gets the caller as owner;
 * giving it to somebody else, and changing or deleting a row that is not the caller's own, need `writeAll`.
 * The column `owner_user_id` is nullable: a row from before the entity was owned has no owner and only `readAll` sees it.
 */
@FilterDef(
    name = OwnedFilters.PERSON,
    defaultCondition = "(:system = true or owner_user_id = :userId)",
    autoEnabled = true,
    applyToLoadByKey = true,
    parameters = [
        ParamDef(name = "system", type = Boolean::class, resolver = SystemParameter::class),
        ParamDef(name = "held", type = String::class, resolver = HeldParameter::class),
        ParamDef(name = "userId", type = UUID::class, resolver = OwnerUserParameter::class),
    ],
)
@MappedSuperclass
public abstract class PersonOwnedEntity : TenantScopedEntity() {
    /** The entity's `recordAccess.writeAll` permission, from its manifest. */
    protected abstract val writeAllPermission: String

    @field:Column(name = "owner_user_id", nullable = true)
    public open var ownerUserId: UUID? = null

    @field:Transient
    private var loadedOwner: UUID? = null

    @PostLoad
    internal fun rememberOwner() {
        loadedOwner = ownerUserId
    }

    // Known limit: these checks are entity callbacks. A bulk HQL update or delete is filtered like a read but never
    // calls them, so module code changes owned rows through entities only.
    @PrePersist
    internal fun stampOwner() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        if (ownerUserId == null) {
            // System work may add a row with no owner; a person's row is theirs.
            if (!scope.system) ownerUserId = scope.userId
        } else if (ownerUserId != scope.userId) {
            requireWriteAll(scope, writeAllPermission)
        }
        // The row is as saved: a change or delete in the same transaction is judged against this owner.
        loadedOwner = ownerUserId
    }

    @PreUpdate
    internal fun checkUpdate() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        if (ownerUserId != loadedOwner || loadedOwner != scope.userId) requireWriteAll(scope, writeAllPermission)
    }

    @PreRemove
    internal fun checkRemove() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        if (loadedOwner != scope.userId) requireWriteAll(scope, writeAllPermission)
    }
}

/**
 * The base of a tenant-scoped entity whose rows belong to a department of the tenant (manifest `recordAccess.rule`
 * `department`); the class adds `@Filter(name = OwnedFilters.DEPARTMENT, condition = "(:system = true or
 * 'Module.Entity.ReadAll' in (:held) or department_id in (:departmentIds))")`. A caller sees the rows of the departments
 * they belong to, or all with `readAll`. The column `department_id` is nullable: a row from before the entity was owned
 * has no department. A caller in no department sees none; adding a row needs a department, which the use case chooses
 * ([departmentId] is set before the row is saved), and giving a row to another department needs `writeAll`.
 */
@FilterDef(
    name = OwnedFilters.DEPARTMENT,
    defaultCondition = "(:system = true or department_id in (:departmentIds))",
    autoEnabled = true,
    applyToLoadByKey = true,
    parameters = [
        ParamDef(name = "system", type = Boolean::class, resolver = SystemParameter::class),
        ParamDef(name = "held", type = String::class, resolver = HeldParameter::class),
        ParamDef(name = "departmentIds", type = UUID::class, resolver = DepartmentsParameter::class),
    ],
)
@MappedSuperclass
public abstract class DepartmentOwnedEntity : TenantScopedEntity() {
    /** The entity's `recordAccess.writeAll` permission, from its manifest. */
    protected abstract val writeAllPermission: String

    @field:Column(name = "department_id", nullable = true)
    public open var departmentId: UUID? = null

    @field:Transient
    private var loadedDepartment: UUID? = null

    @PostLoad
    internal fun rememberDepartment() {
        loadedDepartment = departmentId
    }

    @PrePersist
    internal fun checkInsert() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        val department = departmentId
        if (department == null) {
            if (!scope.system) throw PlatformException(PlatformErrors.FORBIDDEN)
        } else if (department !in scope.departmentIds) {
            requireWriteAll(scope, writeAllPermission)
        }
        loadedDepartment = departmentId
    }

    @PreUpdate
    internal fun checkUpdate() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        // Giving a row to another department, or changing a row of a department the caller is not in (readAll sees it).
        if (departmentId != loadedDepartment || !inCallersDepartment(scope)) requireWriteAll(scope, writeAllPermission)
    }

    @PreRemove
    internal fun checkRemove() {
        val scope = RecordScopes.current ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        if (!inCallersDepartment(scope)) requireWriteAll(scope, writeAllPermission)
    }

    private fun inCallersDepartment(scope: RecordScope): Boolean = loadedDepartment?.let { it in scope.departmentIds } ?: false
}

private fun requireWriteAll(
    scope: RecordScope,
    permission: String,
) {
    if (!scope.holds(permission)) throw PlatformException(PlatformErrors.FORBIDDEN)
}
