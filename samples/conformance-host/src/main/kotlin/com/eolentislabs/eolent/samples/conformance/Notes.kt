package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.SoftDeletable
import com.eolentislabs.eolent.data.SoftDeleteFilters
import com.eolentislabs.eolent.data.SoftDeleteOperations
import com.eolentislabs.eolent.data.SoftDeletePurger
import com.eolentislabs.eolent.data.SoftDeleteTarget
import com.eolentislabs.eolent.data.SoftDeleteViews
import com.eolentislabs.eolent.data.SoftDeletion
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.files.api.FileItem
import com.eolentislabs.eolent.files.api.RecordFilesApi
import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.ErrorCode
import com.eolentislabs.eolent.kernel.errors.ErrorType
import com.eolentislabs.eolent.kernel.errors.ModuleException
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.persistence.VersionedRecord
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListFilterType
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.SoftDeleteEndpoints
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.persistence.Column
import jakarta.persistence.Embedded
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.hibernate.annotations.Filter
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Profile
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors

// The two entities of the conformance category "soft delete" (hub spec/soft-delete.md): a note is deleted by a flag and
// can be restored or purged, a stamp is deleted for good. The manifest (notes/module.json) says so; the note's class
// implements the kernel's SoftDeletable and carries the filter next to the tenant filter its base class brings.

/** A note, as the API represents it; a deleted one (only in the list of deleted records) shows when and by whom. */
data class Note(
    val id: UUID,
    val code: String?,
    val title: String,
    val label: String?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    val deletedAt: Instant? = null,
    val deletedBy: UUID? = null,
)

/** A stamp, as the API represents it. */
data class Stamp(
    val id: UUID,
    val title: String,
    val label: String?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A note as it is stored: its code is unique in the tenant whether the note is deleted or not. */
@Entity
@Table(name = "note")
@Filter(name = SoftDeleteFilters.NAME)
open class NoteRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(length = 60) open var code: String? = null,
    @field:Column(nullable = false, length = 200) open var title: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity(),
    SoftDeletable,
    VersionedRecord {
    @field:Column(length = 60)
    open var label: String? = null

    override val recordVersion: String get() = etag

    override fun newRecordVersion() {
        etag = UUID.randomUUID().toString()
    }

    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    @field:Embedded
    override var deletion: SoftDeletion = SoftDeletion()

    open fun toNote(): Note = Note(id, code, title, label, etag, createdAt, updatedAt, deletion.deletedAt, deletion.deletedBy)
}

/** A stamp as it is stored: tenant-scoped and removed for good. */
@Entity
@Table(name = "stamp")
open class StampRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var title: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    @field:Column(length = 60)
    open var label: String? = null

    open fun toStamp(): Stamp = Stamp(id, title, label, etag, createdAt, updatedAt)
}

private const val CREATED = 201
private const val NO_CONTENT = 204
private const val MAX_TEXT = 200
private const val MAX_CODE = 60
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

private fun id(raw: String): UUID = runCatching { UUID.fromString(raw) }.getOrNull() ?: throw NotFoundException()

/** The notes of the current tenant: a deleted one is hidden by the data layer and is listed, restored and purged by the actions. */
@RestController
@Suppress("LongParameterList", "TooManyFunctions") // The operations on one note, and what those on many call.
class NotesController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val deletedList: SoftDeleteEndpoints,
    private val softDelete: SoftDeleteOperations,
    private val target: SoftDeleteTarget<NoteRow>,
) {
    @GetMapping("/api/v1/notes")
    @EolentOperation("notesNotesList")
    @EolentList(
        sortable = ["createdAt"],
        defaultSort = "createdAt",
        filters = [ListFilter(SoftDeleteEndpoints.DELETED, ListFilterType.BOOLEAN)],
        searchable = true,
    )
    fun list(request: ListRequest): ListPage<Note> {
        val deleted = deletedList.requestsDeleted(request, RESTORE, PURGE)
        // A sample: the tenant's notes are few, so they are read whole, searched and ordered here.
        val all =
            unitOfWork.run {
                val read = { em.createQuery("select n from NoteRow n", NoteRow::class.java).resultList.map { it.toNote() } }
                if (deleted) {
                    SoftDeleteViews.including(em) {
                        em
                            .createQuery("select n from NoteRow n where n.deletion.isDeleted = true", NoteRow::class.java)
                            .resultList
                            .map { it.toNote() }
                    }
                } else {
                    read()
                }
            }
        val q = request.search?.lowercase()
        val matching =
            all.filter {
                q == null ||
                    it.code
                        .orEmpty()
                        .lowercase()
                        .contains(q) || it.title.lowercase().contains(q)
            }
        val descending = request.sort.first().descending
        val ascending = compareBy<Note>({ it.createdAt }, { it.id })
        val sorted = matching.sortedWith(if (descending) ascending.reversed() else ascending)
        val anchor = request.after.takeIf { it.size == POSITION }?.let { (at, last) -> Instant.parse(at) to UUID.fromString(last) }
        val rest =
            if (anchor == null) {
                sorted
            } else {
                sorted.filter {
                    val c = it.createdAt.compareTo(anchor.first).takeIf { c -> c != 0 } ?: it.id.compareTo(anchor.second)
                    if (descending) c < 0 else c > 0
                }
            }
        val total = if (request.includeTotal) matching.size.toLong() else null
        return cursors.page(rest.take(request.limit), request, rest.size > request.limit, {
            listOf(it.createdAt.toString(), it.id.toString())
        }, total)
    }

    /**
     * Test-only operation of the module 403 category: a rule of the module (four-eyes) refuses a caller who holds
     * `Notes.Notes.Approve` and names themselves as the approver. The platform checks have passed by the time this runs.
     */
    @PostMapping("/api/v1/notes/actions/approve")
    @EolentOperation("notesNotesApprove")
    fun approve(
        @RequestBody body: Map<String, Any?>,
    ): Map<String, Any?> {
        // "self" or the caller's own id names the caller; the platform checks have already passed.
        val approver = body["approver"]
        val caller = TenantContext.currentCaller
        if (approver == "self" || (caller != null && approver == caller.id.toString())) {
            throw ModuleException(APPROVER_IS_CALLER, "The approver is the caller.")
        }
        return mapOf("approved" to true)
    }

    @PostMapping("/api/v1/notes")
    @EolentOperation("notesNotesCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Note {
        val code = text(body, "code", required = false, max = MAX_CODE)
        val title = text(body, "title", required = true, max = MAX_TEXT)!!
        val label = text(body, "label", required = false, max = MAX_CODE)
        val note =
            taken {
                unitOfWork.run { outbox ->
                    val now = now(clock)
                    val row = NoteRow(ids.next(), code, title, UUID.randomUUID().toString(), now, now)
                    row.label = label
                    em.persist(row)
                    audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
                    row.toNote()
                }
            }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/notes/${note.id}")
        Versions.setETag(response, note.version)
        return note
    }

    @GetMapping("/api/v1/notes/{noteId}")
    @EolentOperation("notesNotesGet")
    fun get(
        @PathVariable noteId: String,
        response: HttpServletResponse,
    ): Note {
        val note = unitOfWork.run { find(noteId).toNote() }
        Versions.setETag(response, note.version)
        return note
    }

    @PatchMapping("/api/v1/notes/{noteId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("notesNotesUpdate", ifMatch = true)
    fun update(
        @PathVariable noteId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Note {
        val changed = change(noteId, patch) { Versions.requireIfMatch(request, it) }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/notes/{noteId}")
    @EolentOperation("notesNotesDelete", ifMatch = true)
    fun delete(
        @PathVariable noteId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        remove(noteId) { Versions.requireIfMatch(request, it) }
        response.status = NO_CONTENT
    }

    /** Changes a note; [check] sees the version it has before anything else is looked at. */
    fun change(
        noteId: String,
        patch: Map<String, Any?>,
        check: (String) -> Unit,
    ): Note =
        taken {
            unitOfWork.run { outbox ->
                val row = find(noteId)
                check(row.etag)
                refuseLocked(row)
                val before = shown(row)
                if ("title" in patch) row.title = text(patch, "title", required = true, max = MAX_TEXT)!!
                // A note may be made without a code; one that a change names is not taken away.
                if ("code" in patch) row.code = text(patch, "code", required = true, max = MAX_CODE)!!
                if ("label" in patch) row.label = text(patch, "label", required = false, max = MAX_CODE)
                row.etag = UUID.randomUUID().toString()
                row.updatedAt = now(clock)
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), AuditChanges.between(before, shown(row)))
                row.toNote()
            }
        }

    /** Deletes a note; [check] as of [change]. */
    fun remove(
        noteId: String,
        check: (String) -> Unit,
    ) {
        unitOfWork.run { outbox ->
            val row = find(noteId)
            check(row.etag)
            refuseLocked(row)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            // The data layer turns this into the flag: the row stays, hidden, with who and when.
            em.remove(row)
        }
    }

    // The module's rule: a note labelled "locked" can be neither changed nor deleted.
    private fun refuseLocked(row: NoteRow) {
        if (row.label == LOCKED_LABEL) throw ModuleException(LOCKED, "The note is locked.")
    }

    @PostMapping("/api/v1/notes/{noteId}/actions/restore")
    @EolentOperation("notesNotesRestore")
    fun restore(
        @PathVariable noteId: String,
        response: HttpServletResponse,
    ): Note {
        val restored = bringBack(noteId)
        Versions.setETag(response, restored.version)
        return restored
    }

    /** Restores a deleted note. */
    fun bringBack(noteId: String): Note =
        unitOfWork.run { outbox ->
            val row = softDelete.restore(target, id(noteId), outbox)
            row.etag = UUID.randomUUID().toString()
            row.updatedAt = now(clock)
            row.toNote()
        }

    @PostMapping("/api/v1/notes/{noteId}/actions/purge")
    @EolentOperation("notesNotesPurge")
    fun purge(
        @PathVariable noteId: String,
        response: HttpServletResponse,
    ) {
        unitOfWork.run { outbox -> softDelete.purge(target, id(noteId), outbox) }
        response.status = NO_CONTENT
    }

    private fun shown(row: NoteRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("code", row.code)
            .put("title", row.title)
            .put("label", row.label)
            .put("createdAt", row.createdAt.toString())

    private fun find(noteId: String): NoteRow = em.find(NoteRow::class.java, id(noteId)) ?: throw NotFoundException()

    // The code is unique in the tenant, deleted notes included: the same 409 whoever asks, naming no note.
    private fun <T> taken(work: () -> T): T =
        try {
            work()
        } catch (violation: UniqueViolationException) {
            if (violation.constraintName == CODE_CONSTRAINT) throw ModuleException(CODE_TAKEN, "The note code is taken.")
            throw violation
        }

    companion object {
        const val MODULE = "notes"
        const val ENTITY = "Note"
        const val RESTORE = "Notes.Notes.Restore"
        const val PURGE = "Notes.Notes.Purge"
        const val CODE_CONSTRAINT = "ux_note_code"
        val CODE_TAKEN = ErrorType(ErrorCode.module("Notes", "Notes", "CodeTaken"), 409)
        const val LOCKED_LABEL = "locked"
        val LOCKED = ErrorType(ErrorCode.module("Notes", "Notes", "Locked"), 409)
        val APPROVER_IS_CALLER = ErrorType(ErrorCode.module("Notes", "Notes", "ApproverIsCaller"), 403)
    }
}

/** The files of a note (hub `spec/files.md`): a deleted note has none for anybody, and they are back after a restore. */
@RestController
class NoteFilesController(
    private val files: RecordFilesApi,
    private val em: EntityManager,
    private val unitOfWork: UnitOfWork,
) {
    @GetMapping("/api/v1/notes/{noteId}/files")
    @EolentOperation("notesNoteFilesList")
    @EolentList(sortable = ["createdAt", "name", "size"], defaultSort = "-createdAt")
    fun list(
        @PathVariable noteId: String,
        request: ListRequest,
    ): ListPage<FileItem> = files.list(owner(noteId), request)

    @PostMapping("/api/v1/notes/{noteId}/files")
    @EolentOperation("notesNoteFilesCreate")
    fun create(
        @PathVariable noteId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = files.upload(owner(noteId), request, response)

    @DeleteMapping("/api/v1/notes/{noteId}/files/{fileId}")
    @EolentOperation("notesNoteFilesDelete")
    fun delete(
        @PathVariable noteId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.remove(owner(noteId), fileId, response)

    @GetMapping("/api/v1/notes/{noteId}/files/{fileId}/content")
    @EolentOperation("notesNoteFilesDownload")
    fun download(
        @PathVariable noteId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.download(owner(noteId), fileId, response)

    @PutMapping("/api/v1/notes/{noteId}/files/{fileId}/public-image")
    @EolentOperation("notesNoteFilesPublish", alsoRequires = ["Notes.Notes.Update"])
    fun publish(
        @PathVariable noteId: String,
        @PathVariable fileId: String,
    ): FileItem = files.publish(owner(noteId), fileId)

    @DeleteMapping("/api/v1/notes/{noteId}/files/{fileId}/public-image")
    @EolentOperation("notesNoteFilesUnpublish", alsoRequires = ["Notes.Notes.Update"])
    fun unpublish(
        @PathVariable noteId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.unpublish(owner(noteId), fileId, response)

    // Found under the tenant and the soft delete filters: a note of another tenant, or a deleted one, does not exist.
    private fun owner(noteId: String): FileOwner {
        val id = id(noteId)
        if (unitOfWork.run { em.find(NoteRow::class.java, id) } == null) throw NotFoundException()
        return FileOwner("Notes.Note", id)
    }
}

/** The stamps of the current tenant: deleted for good. */
@RestController
class StampsController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
) {
    @PostMapping("/api/v1/stamps")
    @EolentOperation("notesStampsCreate")
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Stamp {
        val title = text(body, "title", required = true, max = MAX_TEXT)!!
        val label = text(body, "label", required = false, max = MAX_CODE)
        val stamp =
            unitOfWork.run { outbox ->
                val now = now(clock)
                val row = StampRow(ids.next(), title, UUID.randomUUID().toString(), now, now)
                row.label = label
                em.persist(row)
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
                row.toStamp()
            }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/stamps/${stamp.id}")
        Versions.setETag(response, stamp.version)
        return stamp
    }

    @GetMapping("/api/v1/stamps/{stampId}")
    @EolentOperation("notesStampsGet")
    fun get(
        @PathVariable stampId: String,
        response: HttpServletResponse,
    ): Stamp {
        val stamp = unitOfWork.run { find(stampId).toStamp() }
        Versions.setETag(response, stamp.version)
        return stamp
    }

    @PatchMapping("/api/v1/stamps/{stampId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("notesStampsUpdate", ifMatch = true)
    fun update(
        @PathVariable stampId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Stamp {
        val changed = change(stampId, patch) { Versions.requireIfMatch(request, it) }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/stamps/{stampId}")
    @EolentOperation("notesStampsDelete", ifMatch = true)
    fun delete(
        @PathVariable stampId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        remove(stampId) { Versions.requireIfMatch(request, it) }
        response.status = NO_CONTENT
    }

    /** Changes a stamp; [check] sees the version it has before anything else is looked at. */
    fun change(
        stampId: String,
        patch: Map<String, Any?>,
        check: (String) -> Unit,
    ): Stamp =
        unitOfWork.run { outbox ->
            val row = find(stampId)
            check(row.etag)
            val before = shown(row)
            if ("title" in patch) row.title = text(patch, "title", required = true, max = MAX_TEXT)!!
            if ("label" in patch) row.label = text(patch, "label", required = false, max = MAX_CODE)
            row.etag = UUID.randomUUID().toString()
            row.updatedAt = now(clock)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), AuditChanges.between(before, shown(row)))
            row.toStamp()
        }

    /** Removes a stamp for good; [check] as of [change]. */
    fun remove(
        stampId: String,
        check: (String) -> Unit,
    ) {
        unitOfWork.run { outbox ->
            val row = find(stampId)
            check(row.etag)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            em.remove(row)
        }
    }

    private fun shown(row: StampRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("title", row.title)
            .put("label", row.label)
            .put("createdAt", row.createdAt.toString())

    private fun find(stampId: String): StampRow = em.find(StampRow::class.java, id(stampId)) ?: throw NotFoundException()

    private companion object {
        const val MODULE = "notes"
        const val ENTITY = "Stamp"
    }
}

/** The notes have files (they go with the row at a purge) and are the target of restore, purge and the purge job. */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class NotesConfiguration {
    @Bean
    fun notesWithFiles(): RecordWithFiles = RecordWithFiles(NoteRow::class.java, "Notes.Note") { (it as NoteRow).id }

    @Bean
    fun noteTarget(): SoftDeleteTarget<NoteRow> = SoftDeleteTarget(NoteRow::class.java, "notes", "Note")
}

/** The body of the test-only operation that moves the time a note was deleted into the past. */
data class BackdateRequest(
    val id: UUID? = null,
    val daysAgo: Double? = null,
)

/**
 * What the retention test of the hub's soft delete category needs (`spec/soft-delete.md` section 5): two test-only
 * operations outside `/api/`, for a caller who holds `Notes.Notes.Purge`. One moves `deletedAt` of a deleted note into the
 * past, the other runs the purge job's work once over every tenant, as the scheduler would (the retention period is the
 * default, 30 days). They are not mapped under a production profile.
 */
@RestController
@Profile("!production & !prod")
class SoftDeleteConformanceController(
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val purger: SoftDeletePurger,
    private val access: AccessEvaluator,
    private val clock: Clock,
) {
    @PostMapping("/conformance/soft-delete/backdate")
    fun backdate(
        @RequestBody body: BackdateRequest,
    ): ResponseEntity<Void> {
        val caller = requirePurge()
        val id = required(body.id, "id")
        val days = required(body.daysAgo, "daysAgo")
        // Outside /api/ no tenant is resolved: the caller's own is the one.
        TenantContext.run(caller.tenantId, caller) {
            unitOfWork.run {
                val row = SoftDeleteViews.including(em) { em.find(NoteRow::class.java, id) }
                if (row == null || !row.deletion.isDeleted) throw NotFoundException()
                row.deletion.deletedAt = clock.instant().minusMillis((days * MILLIS_PER_DAY).toLong()).truncatedTo(ChronoUnit.MICROS)
            }
        }
        return ResponseEntity.noContent().build()
    }

    @PostMapping("/conformance/soft-delete/run-retention")
    fun runRetention(): ResponseEntity<Void> {
        requirePurge()
        // The job runs as the system, with no caller: a thread of its own does not inherit the caller's scope.
        val result =
            Executors.newVirtualThreadPerTaskExecutor().use { threads ->
                try {
                    threads.submit(Callable { purger.purgeExpired() }).get()
                } catch (failure: ExecutionException) {
                    throw failure.cause ?: failure
                }
            }
        check(result.left == 0) { "${result.left} deleted records could not be purged." }
        return ResponseEntity.noContent().build()
    }

    private fun <T> required(
        value: T?,
        name: String,
    ): T = value ?: throw ValidationException(listOf(ValidationItem(PlatformErrors.Items.REQUIRED, ProblemLocation.Pointer("/$name"))))

    private fun requirePurge(): Caller {
        val caller = TenantContext.currentCaller ?: throw PlatformException(PlatformErrors.FORBIDDEN)
        if (!access.holds(caller, caller.tenantId, PermissionName(NotesController.PURGE))) throw PlatformException(PlatformErrors.FORBIDDEN)
        return caller
    }

    private companion object {
        const val MILLIS_PER_DAY = 86_400_000.0
    }
}
