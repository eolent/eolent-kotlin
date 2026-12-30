package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.domain.Department
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.DepartmentNames
import com.eolentislabs.eolent.kernel.access.NamedDepartment
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/** A change of a department (JSON Merge Patch): a null property is left alone. */
public data class UpdateDepartment(
    val name: String? = null,
    val isActive: Boolean? = null,
)

/** The reads of the departments of the current tenant. They go to the store directly. */
public class DepartmentQueries(
    private val departments: DepartmentStore,
    private val members: DepartmentMemberStore,
    private val stores: IdentityStores,
) {
    /** One department; `404` when the tenant has none with [id]. */
    public fun get(id: UUID): Department = departments.get(id) ?: throw NotFoundException()

    public fun list(
        limit: Int,
        after: DepartmentPosition?,
        ascending: Boolean,
    ): DepartmentPage = departments.list(limit, after, ascending)

    public fun count(): Int = departments.count()

    /** The users that belong to a department, by address. */
    public fun members(departmentId: UUID): List<Principal> {
        get(departmentId)
        return members
            .memberIds(departmentId)
            .mapNotNull { stores.principals.get(it) }
            .sortedBy { it.email }
    }

    /** The active departments of [userId]: what `GET /api/v1/me/departments` shows. */
    public fun activeDepartmentsOf(userId: UUID): List<Department> = members.activeDepartmentsOf(userId)
}

/**
 * The changes of the departments of the current tenant and who belongs to them (hub ADR 0034, `spec/record-access.md` section 5): each
 * change validates, changes and commits through the [UnitOfWork], with its audit entry. A department is deactivated,
 * never deleted.
 */
public class DepartmentService(
    private val departments: DepartmentStore,
    private val members: DepartmentMemberStore,
    private val stores: IdentityStores,
    private val unitOfWork: UnitOfWork,
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cache: DepartmentMembershipCache,
    audit: AuditTrail? = null,
) {
    private val auditing = DepartmentAudit(audit)

    /** Creates a department; the name is unique in the tenant, in any case. */
    public fun create(name: String?): Department {
        DepartmentValidation.check(name, nameRequired = true)
        val trimmed = checkNotNull(name).trim()
        return deciding(trimmed) {
            unitOfWork.run { outbox ->
                ensureNameFree(trimmed, null)
                val now = now()
                val department = Department(ids.next(), TenantContext.requireTenantId(), trimmed, true, now, now, newVersion())
                departments.add(department)
                auditing.record(outbox, AuditKind.CREATE, department, null)
                department
            }
        }
    }

    /** Renames a department or switches it on or off; [precondition] checks the loaded department first (the `If-Match`). */
    public fun update(
        id: UUID,
        change: UpdateDepartment,
        precondition: (Department) -> Unit = {},
    ): Department {
        val updated =
            deciding(change.name?.trim().orEmpty()) {
                unitOfWork.runRetryingConflicts { outbox ->
                    val department = departments.get(id) ?: throw NotFoundException()
                    precondition(department)
                    DepartmentValidation.check(change.name, nameRequired = false)
                    val before = auditing.shown(department)
                    val version = department.version
                    val name = change.name?.trim()
                    val renamed = name != null && name != department.name
                    val switched = change.isActive != null && change.isActive != department.isActive
                    if (renamed) {
                        ensureNameFree(checkNotNull(name), department.id)
                        department.name = name
                    }
                    if (switched) department.isActive = checkNotNull(change.isActive)
                    if (renamed || switched) {
                        department.updatedAt = now()
                        department.version = newVersion()
                        if (!departments.update(department, version)) throw ConcurrencyConflictException()
                        auditing.record(outbox, AuditKind.UPDATE, department, before)
                    }
                    department
                }
            }
        cache.clear()
        return updated
    }

    /**
     * Makes a user a member of a department; a user that is a member already, also one that a concurrent request made a
     * member, is left as it is. `404` for a department or a user the tenant does not have.
     */
    public fun addMember(
        departmentId: UUID,
        userId: UUID,
    ) {
        try {
            unitOfWork.run { outbox ->
                departments.get(departmentId) ?: throw NotFoundException()
                stores.principals.get(userId) ?: throw NotFoundException()
                if (members.addMember(
                        departmentId,
                        userId,
                        now(),
                    )
                ) {
                    auditing.recordMember(outbox, AuditKind.CREATE, departmentId, userId)
                }
            }
        } catch (_: UniqueViolationException) {
            // A concurrent request made the same membership: it is left as it is.
        }
        cache.clear()
    }

    /** Takes a user out of a department; one that is not a member changes nothing. */
    public fun removeMember(
        departmentId: UUID,
        userId: UUID,
    ) {
        unitOfWork.run { outbox ->
            departments.get(departmentId) ?: throw NotFoundException()
            if (members.removeMember(departmentId, userId)) auditing.recordMember(outbox, AuditKind.DELETE, departmentId, userId)
        }
        cache.clear()
    }

    private fun ensureNameFree(
        name: String,
        self: UUID?,
    ) {
        val existing = departments.findByName(Department.normalize(name))
        if (existing != null && existing.id != self) throw nameTaken(name)
    }

    // The check of the name is read-then-write: two requests with the same name that pass it together are decided by the
    // unique index, which gives the same answer.
    private fun <T> deciding(
        name: String,
        work: () -> T,
    ): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == DepartmentStore.NAME_CONSTRAINT) throw nameTaken(name)
            throw violation
        }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    public companion object {
        public val NAME_TAKEN: ErrorType = ErrorType(ErrorCode.module("Identity", "Departments", "NameTaken"), 409)

        internal fun nameTaken(name: String) = ModuleException(NAME_TAKEN, "The department name is taken.", mapOf("name" to name))

        private fun newVersion(): String = UUID.randomUUID().toString().replace("-", "")
    }
}

/**
 * The departments of a person, kept for at most [duration] (hub `spec/record-access.md` bounds it at 60 seconds), per
 * tenant and person. A change in this process drops everything at once; another instance keeps its entries until they
 * expire.
 */
public class DepartmentMembershipCache(
    private val clock: Clock,
    private val duration: Duration = LIFETIME,
) {
    private data class Entry(
        val departments: Set<UUID>,
        val expiresAt: Instant,
    )

    private val entries = ConcurrentHashMap<Pair<UUID, UUID>, Entry>()

    // Bumped by every clear: a read that began before a change must not store what it read after the change cleared the cache.
    private val generation = AtomicLong()

    /** The generation to take before a read and give back to [put]: a put whose generation is not the current one is dropped. */
    public fun generation(): Long = generation.get()

    /** The kept departments of [userId] in [tenantId], while they are fresh; null otherwise. */
    public fun get(
        tenantId: UUID,
        userId: UUID,
    ): Set<UUID>? = entries[tenantId to userId]?.takeIf { it.expiresAt.isAfter(clock.instant()) }?.departments

    public fun put(
        tenantId: UUID,
        userId: UUID,
        departments: Set<UUID>,
        readAtGeneration: Long,
    ) {
        if (duration.isZero) return
        val now = clock.instant()
        if (entries.size >= MAX_ENTRIES) entries.values.removeIf { !it.expiresAt.isAfter(now) }
        if (entries.size >= MAX_ENTRIES) return
        // compute is atomic per key and clear() bumps the generation first, so a put that read before a clear never lands after it.
        entries.compute(tenantId to userId) { _, kept ->
            if (generation.get() == readAtGeneration) Entry(departments, now.plus(duration)) else kept
        }
    }

    /** Forgets everything: a department or a membership changed. */
    public fun clear() {
        generation.incrementAndGet()
        entries.clear()
    }

    public companion object {
        /** How long an entry is kept: 30 seconds (the bound of the specification is 60). */
        public val LIFETIME: Duration = Duration.ofSeconds(30)
        private const val MAX_ENTRIES = 10_000
    }
}

/** The kernel's view of the departments (hub ADR 0034): the active departments of a person in the current tenant. */
public class IdentityDepartmentMembership(
    private val members: DepartmentMemberStore,
    private val cache: DepartmentMembershipCache,
    private val departments: DepartmentStore,
) : DepartmentMembership {
    override fun isActive(departmentId: UUID): Boolean = departments.get(departmentId)?.isActive == true

    override fun departmentsOf(userId: UUID): Set<UUID> {
        val tenant = TenantContext.requireTenantId()
        cache.get(tenant, userId)?.let { return it }
        val generation = cache.generation()
        val found = members.activeDepartmentsOf(userId).mapTo(HashSet()) { it.id }
        cache.put(tenant, userId, found, generation)
        return found
    }
}

/** The kernel's departments by name (hub spec/import.md section 4), compared as their stored normalised form. */
public class IdentityDepartmentNames(
    private val departments: DepartmentStore,
) : DepartmentNames {
    override fun findActive(
        names: List<String>,
        among: Set<UUID>?,
    ): List<NamedDepartment> =
        departments
            .findActiveByNames(names.map(Department::normalize).distinct(), among)
            .map { NamedDepartment(it.id, it.name) }
}

/** The checks of the department requests that need no data. */
internal object DepartmentValidation {
    fun check(
        name: String?,
        nameRequired: Boolean,
    ) {
        val item =
            when {
                name == null -> PlatformErrors.Items.REQUIRED.takeIf { nameRequired }
                name.isBlank() -> PlatformErrors.Items.REQUIRED
                name.trim().length > Department.NAME_LENGTH -> PlatformErrors.Items.TOO_LONG
                else -> null
            }
        if (item != null) throw ValidationException(listOf(ValidationItem(item, ProblemLocation.Pointer("/name"))))
    }
}

/** The audit entries of the department changes: the change set is what the API shows, less its version and updatedAt. */
internal class DepartmentAudit(
    private val audit: AuditTrail?,
) {
    fun record(
        outbox: Outbox,
        kind: AuditKind,
        department: Department,
        before: ObjectNode?,
    ) {
        audit?.recordChange(
            outbox,
            MODULE,
            ENTITY,
            kind,
            department.id.toString(),
            AuditChanges.between(before, shown(department)),
        )
    }

    fun recordMember(
        outbox: Outbox,
        kind: AuditKind,
        departmentId: UUID,
        userId: UUID,
    ) {
        val node =
            JsonNodeFactory.instance
                .objectNode()
                .put("departmentId", departmentId.toString())
                .put("userId", userId.toString())
        val changes = if (kind == AuditKind.DELETE) emptyList() else AuditChanges.between(null, node)
        audit?.recordChange(outbox, MODULE, MEMBER, kind, "$departmentId/$userId", changes)
    }

    fun shown(department: Department): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", department.id.toString())
            .put("name", department.name)
            .put("isActive", department.isActive)
            .put("createdAt", department.createdAt.toString())

    private companion object {
        const val MODULE = "identity"
        const val ENTITY = "Department"
        const val MEMBER = "DepartmentMember"
    }
}
