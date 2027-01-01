package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.DepartmentOwnedEntity
import com.eolentislabs.eolent.data.OwnedFilters
import com.eolentislabs.eolent.data.PersonOwnedEntity
import com.eolentislabs.eolent.files.api.FileItem
import com.eolentislabs.eolent.files.api.RecordFilesApi
import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.kernel.access.DepartmentMembership
import com.eolentislabs.eolent.kernel.access.RecordOwnership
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
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.hibernate.annotations.Filter
import org.springframework.context.annotation.Bean
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

// The two entities of the conformance category "own records" (hub spec/record-access.md): a register belongs to a
// department of the tenant, a ticket to the person who made it. The class of each row extends the kernel's owned base
// class and carries the filter with its own readAll permission; the manifest (registers/module.json) names the rule.

/** A register, as the API represents it. */
data class Register(
    val id: UUID,
    val title: String,
    val number: String?,
    val departmentId: UUID?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A ticket, as the API represents it. */
data class Ticket(
    val id: UUID,
    val title: String,
    val label: String?,
    val ownerUserId: UUID?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A register as it is stored: owned by a department; the number is unique in the tenant. */
@Entity
@Table(name = "register")
@Filter(
    name = OwnedFilters.DEPARTMENT,
    condition = "(:system = true or 'Registers.Registers.ReadAll' in (:held) or department_id in (:departmentIds))",
)
open class RegisterRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var title: String = "",
    @field:Column(length = 60) open var number: String? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : DepartmentOwnedEntity() {
    override val writeAllPermission: String get() = RegistersController.WRITE_ALL

    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    open fun toRegister(): Register = Register(id, title, number, departmentId, etag, createdAt, updatedAt)
}

/** A ticket as it is stored: owned by the person who made it. */
@Entity
@Table(name = "ticket")
@Filter(
    name = OwnedFilters.PERSON,
    condition = "(:system = true or 'Registers.Tickets.ReadAll' in (:held) or owner_user_id = :userId)",
)
open class TicketRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var title: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : PersonOwnedEntity() {
    override val writeAllPermission: String get() = TicketsController.WRITE_ALL

    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    @field:Column(length = 60)
    open var label: String? = null

    open fun toTicket(): Ticket = Ticket(id, title, label, ownerUserId, etag, createdAt, updatedAt)
}

private const val CREATED = 201
private const val NO_CONTENT = 204
private const val MAX_TITLE = 200
private const val MAX_NUMBER = 60
private const val POSITION = 2

private fun now(clock: Clock): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

private fun text(
    body: Map<String, Any?>,
    name: String,
    required: Boolean,
    max: Int,
): String? {
    val value = body[name]
    val problem =
        when {
            value == null -> PlatformErrors.Items.REQUIRED.takeIf { required }
            value !is String -> PlatformErrors.Items.INVALID
            value.isBlank() -> PlatformErrors.Items.REQUIRED
            value.length > max -> PlatformErrors.Items.TOO_LONG
            else -> null
        }
    if (problem != null) throw ValidationException(listOf(ValidationItem(problem, ProblemLocation.Pointer("/$name"))))
    return value as String?
}

private fun departmentOf(body: Map<String, Any?>): UUID? {
    val value = body["departmentId"] ?: return null
    return (value as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        ?: throw ValidationException(listOf(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/departmentId"))))
}

private fun id(raw: String): UUID = runCatching { UUID.fromString(raw) }.getOrNull() ?: throw NotFoundException()

/** The page of the rows the caller can see (the filter has already left the others out), oldest first or newest first. */
private fun <T> visiblePage(
    cursors: ListCursors,
    request: ListRequest,
    rows: List<T>,
    createdAt: (T) -> Instant,
    id: (T) -> UUID,
): ListPage<T> {
    val descending = request.sort.first().descending
    val ascending = compareBy<T>({ createdAt(it) }, { id(it) })
    val sorted = rows.sortedWith(if (descending) ascending.reversed() else ascending)
    // The position is the sort values of the last item of the previous page, so the next page goes on from there.
    val anchor = request.after.takeIf { it.size == POSITION }?.let { (at, last) -> Instant.parse(at) to UUID.fromString(last) }
    val rest =
        if (anchor == null) {
            sorted
        } else {
            sorted.filter {
                val c = createdAt(it).compareTo(anchor.first).takeIf { c -> c != 0 } ?: id(it).compareTo(anchor.second)
                if (descending) c < 0 else c > 0
            }
        }
    val total = if (request.includeTotal) rows.size.toLong() else null
    return cursors.page(rest.take(request.limit), request, rest.size > request.limit, {
        listOf(createdAt(it).toString(), id(it).toString())
    }, total)
}

private fun shown(
    row: ObjectNode,
    title: String,
    createdAt: Instant,
): ObjectNode = row.put("title", title).put("createdAt", createdAt.toString())

/** The registers of the caller's departments (all, with Registers.Registers.ReadAll). */
@RestController
class RegistersController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val departments: DepartmentMembership,
) {
    @GetMapping("/api/v1/registers")
    @EolentOperation("registersRegistersList")
    @EolentList(sortable = ["createdAt"], defaultSort = "createdAt", filters = [ListFilter("departmentId", ListFilterType.UUID)])
    fun list(request: ListRequest): ListPage<Register> {
        // A sample: the registers the caller sees are few, so they are read whole and ordered here.
        val all =
            unitOfWork
                .run {
                    em
                        .createQuery(
                            "select r from RegisterRow r",
                            RegisterRow::class.java,
                        ).resultList
                        .map { it.toRegister() }
                }.filter { register ->
                    request.equal["departmentId"].let {
                        it.isNullOrEmpty() ||
                            register.departmentId?.let { id -> id in it } ?: false
                    }
                }
        return visiblePage(cursors, request, all, { it.createdAt }, { it.id })
    }

    @PostMapping("/api/v1/registers")
    @EolentOperation("registersRegistersCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Register {
        val title = text(body, "title", required = true, max = MAX_TITLE)!!
        val number = text(body, "number", required = false, max = MAX_NUMBER)
        val register =
            taken {
                unitOfWork.run { outbox ->
                    // The department: the one named when the caller may, the only one they belong to when none is named.
                    val department = RecordOwnership.chooseDepartment(departments, WRITE_ALL, departmentOf(body))
                    val now = now(clock)
                    val row =
                        RegisterRow(ids.next(), title, number, UUID.randomUUID().toString(), now, now).also {
                            it.departmentId =
                                department
                        }
                    em.persist(row)
                    audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
                    row.toRegister()
                }
            }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/registers/${register.id}")
        Versions.setETag(response, register.version)
        return register
    }

    @GetMapping("/api/v1/registers/{registerId}")
    @EolentOperation("registersRegistersGet")
    fun get(
        @PathVariable registerId: String,
        response: HttpServletResponse,
    ): Register {
        val register = unitOfWork.run { find(registerId).toRegister() }
        Versions.setETag(response, register.version)
        return register
    }

    @PatchMapping("/api/v1/registers/{registerId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("registersRegistersUpdate", ifMatch = true)
    fun update(
        @PathVariable registerId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Register {
        val changed =
            taken {
                unitOfWork.run { outbox ->
                    // A register the caller cannot see is not found, whatever they ask to change.
                    val row = find(registerId)
                    Versions.requireIfMatch(request, row.etag)
                    val before = shown(row)
                    if ("title" in patch) row.title = text(patch, "title", required = true, max = MAX_TITLE)!!
                    if ("number" in patch) row.number = text(patch, "number", required = false, max = MAX_NUMBER)
                    // Giving the register to another department needs WriteAll.
                    if ("departmentId" in
                        patch
                    ) {
                        row.departmentId = RecordOwnership.giveAway(departments, WRITE_ALL, row.departmentId, departmentOf(patch))
                    }
                    row.etag = UUID.randomUUID().toString()
                    row.updatedAt = now(clock)
                    audit.recordChange(
                        outbox,
                        MODULE,
                        ENTITY,
                        AuditKind.UPDATE,
                        row.id.toString(),
                        AuditChanges.between(before, shown(row)),
                    )
                    row.toRegister()
                }
            }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/registers/{registerId}")
    @EolentOperation("registersRegistersDelete", ifMatch = true)
    fun delete(
        @PathVariable registerId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        unitOfWork.run { outbox ->
            val row = find(registerId)
            Versions.requireIfMatch(request, row.etag)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            em.remove(row)
        }
        response.status = NO_CONTENT
    }

    private fun shown(row: RegisterRow): ObjectNode =
        shown(JsonNodeFactory.instance.objectNode().put("id", row.id.toString()), row.title, row.createdAt)
            .put("number", row.number)
            .put("departmentId", row.departmentId?.toString())

    private fun find(registerId: String): RegisterRow = em.find(RegisterRow::class.java, id(registerId)) ?: throw NotFoundException()

    // The unique number is decided by the tenant-wide index, whether or not the caller can see the register that has it, and
    // the answer is the same 409 naming nothing of that register. The caller learns that the number is taken, and nothing
    // else: the one exception the specification allows (spec/record-access.md section 4, rule R4).
    private fun <T> taken(work: () -> T): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == NUMBER_CONSTRAINT) throw ModuleException(NUMBER_TAKEN, "The register number is taken.")
            throw violation
        }

    companion object {
        const val MODULE = "registers"
        const val ENTITY = "Register"
        const val WRITE_ALL = "Registers.Registers.WriteAll"
        const val NUMBER_CONSTRAINT = "ux_register_number"
        val NUMBER_TAKEN = ErrorType(ErrorCode.module("Registers", "Registers", "NumberTaken"), 409)
    }
}

/** The files of a register (hub `spec/files.md`): a register the caller cannot see has no files for them either. */
@RestController
class RegisterFilesController(
    private val files: RecordFilesApi,
    private val em: EntityManager,
    private val unitOfWork: UnitOfWork,
) {
    @GetMapping("/api/v1/registers/{registerId}/files")
    @EolentOperation("registersRegisterFilesList")
    @EolentList(sortable = ["createdAt", "name", "size"], defaultSort = "-createdAt")
    fun list(
        @PathVariable registerId: String,
        request: ListRequest,
    ): ListPage<FileItem> = files.list(owner(registerId), request)

    @PostMapping("/api/v1/registers/{registerId}/files")
    @EolentOperation("registersRegisterFilesCreate")
    fun create(
        @PathVariable registerId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = files.upload(owner(registerId), request, response)

    @DeleteMapping("/api/v1/registers/{registerId}/files/{fileId}")
    @EolentOperation("registersRegisterFilesDelete")
    fun delete(
        @PathVariable registerId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.remove(owner(registerId), fileId, response)

    @GetMapping("/api/v1/registers/{registerId}/files/{fileId}/content")
    @EolentOperation("registersRegisterFilesDownload")
    fun download(
        @PathVariable registerId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.download(owner(registerId), fileId, response)

    // Found under the tenant and the department filters: a register of another department, or tenant, does not exist.
    private fun owner(registerId: String): FileOwner {
        val id = id(registerId)
        if (unitOfWork.run { em.find(RegisterRow::class.java, id) } == null) throw NotFoundException()
        return FileOwner("Registers.Register", id)
    }
}

/** The tickets of the caller (all, with Registers.Tickets.ReadAll). */
@RestController
class TicketsController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
) {
    @GetMapping("/api/v1/tickets")
    @EolentOperation("registersTicketsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "createdAt", filters = [ListFilter("ownerUserId", ListFilterType.UUID)])
    fun list(request: ListRequest): ListPage<Ticket> {
        val all =
            unitOfWork
                .run { em.createQuery("select t from TicketRow t", TicketRow::class.java).resultList.map { it.toTicket() } }
                .filter { ticket ->
                    request.equal["ownerUserId"].let {
                        it.isNullOrEmpty() ||
                            ticket.ownerUserId?.let { id -> id in it } ?: false
                    }
                }
        return visiblePage(cursors, request, all, { it.createdAt }, { it.id })
    }

    @PostMapping("/api/v1/tickets")
    @EolentOperation("registersTicketsCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Ticket {
        // The owner is the caller, whatever the body says: the entity's base class writes it.
        val title = text(body, "title", required = true, max = MAX_TITLE)!!
        val label = text(body, "label", required = false, max = MAX_NUMBER)
        val ticket =
            unitOfWork.run { outbox ->
                val now = now(clock)
                val row = TicketRow(ids.next(), title, UUID.randomUUID().toString(), now, now)
                row.label = label
                em.persist(row)
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
                row.toTicket()
            }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/tickets/${ticket.id}")
        Versions.setETag(response, ticket.version)
        return ticket
    }

    @GetMapping("/api/v1/tickets/{ticketId}")
    @EolentOperation("registersTicketsGet")
    fun get(
        @PathVariable ticketId: String,
        response: HttpServletResponse,
    ): Ticket {
        val ticket = unitOfWork.run { find(ticketId).toTicket() }
        Versions.setETag(response, ticket.version)
        return ticket
    }

    @PatchMapping("/api/v1/tickets/{ticketId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("registersTicketsUpdate", ifMatch = true)
    fun update(
        @PathVariable ticketId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Ticket {
        val changed = change(ticketId, patch) { Versions.requireIfMatch(request, it) }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/tickets/{ticketId}")
    @EolentOperation("registersTicketsDelete", ifMatch = true)
    fun delete(
        @PathVariable ticketId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        remove(ticketId) { Versions.requireIfMatch(request, it) }
        response.status = NO_CONTENT
    }

    /** Changes a ticket; [check] sees the version it has before anything else is looked at. */
    fun change(
        ticketId: String,
        patch: Map<String, Any?>,
        check: (String) -> Unit,
    ): Ticket =
        unitOfWork.run { outbox ->
            val row = find(ticketId)
            check(row.etag)
            val before = shown(row)
            if ("title" in patch) row.title = text(patch, "title", required = true, max = MAX_TITLE)!!
            if ("label" in patch) row.label = text(patch, "label", required = false, max = MAX_NUMBER)
            row.etag = UUID.randomUUID().toString()
            row.updatedAt = now(clock)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), AuditChanges.between(before, shown(row)))
            row.toTicket()
        }

    /** Removes a ticket; [check] as of [change]. */
    fun remove(
        ticketId: String,
        check: (String) -> Unit,
    ) {
        unitOfWork.run { outbox ->
            val row = find(ticketId)
            check(row.etag)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            em.remove(row)
        }
    }

    private fun shown(row: TicketRow): ObjectNode =
        shown(JsonNodeFactory.instance.objectNode().put("id", row.id.toString()), row.title, row.createdAt)
            .put("ownerUserId", row.ownerUserId?.toString())
            .put("label", row.label)

    private fun find(ticketId: String): TicketRow = em.find(TicketRow::class.java, id(ticketId)) ?: throw NotFoundException()

    companion object {
        const val MODULE = "registers"
        const val ENTITY = "Ticket"
        const val WRITE_ALL = "Registers.Tickets.WriteAll"
    }
}

/** The registers have files: they go with the row. */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class RegisterFilesConfiguration {
    @Bean
    fun registersWithFiles(): RecordWithFiles = RecordWithFiles(RegisterRow::class.java, "Registers.Register") { (it as RegisterRow).id }
}
