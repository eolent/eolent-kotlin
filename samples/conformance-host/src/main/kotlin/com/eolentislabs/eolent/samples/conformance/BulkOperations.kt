package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.persistence.DeletedRecords
import com.eolentislabs.eolent.web.api.BulkEndpoints
import com.eolentislabs.eolent.web.api.BulkProperty
import com.eolentislabs.eolent.web.api.BulkResponse
import com.eolentislabs.eolent.web.api.EolentBulk
import com.eolentislabs.eolent.web.security.EolentOperation
import jakarta.servlet.http.HttpServletRequest
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

// The operations over several records of the conformance category "many rows" (hub spec/many-rows.md): each record goes
// through the same code as the operation on one, and all of them or none are done.

/** Several notes at once. The code is a unique key, so it cannot be given to several notes. */
@RestController
class NotesBulkController(
    private val bulk: BulkEndpoints,
    private val deleted: DeletedRecords,
    private val notes: NotesController,
) {
    @PostMapping("/api/v1/notes/actions/delete-many")
    @EolentOperation("notesNotesDeleteMany", idempotent = true, alsoRequires = ["Notes.Notes.Delete"])
    @EolentBulk
    fun deleteMany(request: HttpServletRequest): BulkResponse =
        bulk.delete(request, MODULE, ENTITY) { item ->
            notes.remove(item.id, item::requireVersion)
            deleted.versionOf(MODULE, ENTITY, item.id)
        }

    @PostMapping("/api/v1/notes/actions/change-many")
    @EolentOperation("notesNotesChangeMany", idempotent = true, alsoRequires = ["Notes.Notes.Update"])
    @EolentBulk(set = [BulkProperty("title"), BulkProperty("label")])
    fun changeMany(request: HttpServletRequest): BulkResponse =
        bulk.change(request, MODULE, ENTITY) { item, set -> notes.change(item.id, set, item::requireVersion).version }

    @PostMapping("/api/v1/notes/actions/restore-many")
    @EolentOperation("notesNotesRestoreMany", idempotent = true, alsoRequires = ["Notes.Notes.Restore"])
    @EolentBulk
    fun restoreMany(request: HttpServletRequest): BulkResponse =
        bulk.restore(request, MODULE, ENTITY) { item ->
            deleted.requireVersion(MODULE, ENTITY, item.id, item.version.orEmpty())
            notes.bringBack(item.id).version
        }

    private companion object {
        const val MODULE = "notes"
        const val ENTITY = "Note"
    }
}

/** Several stamps at once; a stamp has no soft delete, so nothing is restored. */
@RestController
class StampsBulkController(
    private val bulk: BulkEndpoints,
    private val stamps: StampsController,
) {
    @PostMapping("/api/v1/stamps/actions/delete-many")
    @EolentOperation("notesStampsDeleteMany", idempotent = true, alsoRequires = ["Notes.Stamps.Delete"])
    @EolentBulk
    fun deleteMany(request: HttpServletRequest): BulkResponse =
        bulk.delete(request, MODULE, ENTITY) { item ->
            stamps.remove(item.id, item::requireVersion)
            null
        }

    @PostMapping("/api/v1/stamps/actions/change-many")
    @EolentOperation("notesStampsChangeMany", idempotent = true, alsoRequires = ["Notes.Stamps.Update"])
    @EolentBulk(set = [BulkProperty("title"), BulkProperty("label")])
    fun changeMany(request: HttpServletRequest): BulkResponse =
        bulk.change(request, MODULE, ENTITY) { item, set -> stamps.change(item.id, set, item::requireVersion).version }

    private companion object {
        const val MODULE = "notes"
        const val ENTITY = "Stamp"
    }
}

/** Several tickets at once: a ticket of somebody else is not found, as for one. */
@RestController
class TicketsBulkController(
    private val bulk: BulkEndpoints,
    private val tickets: TicketsController,
) {
    @PostMapping("/api/v1/tickets/actions/delete-many")
    @EolentOperation("registersTicketsDeleteMany", idempotent = true, alsoRequires = ["Registers.Tickets.Delete"])
    @EolentBulk
    fun deleteMany(request: HttpServletRequest): BulkResponse =
        bulk.delete(request, TicketsController.MODULE, TicketsController.ENTITY) { item ->
            tickets.remove(item.id, item::requireVersion)
            null
        }

    @PostMapping("/api/v1/tickets/actions/change-many")
    @EolentOperation("registersTicketsChangeMany", idempotent = true, alsoRequires = ["Registers.Tickets.Update"])
    @EolentBulk(set = [BulkProperty("title"), BulkProperty("label")])
    fun changeMany(request: HttpServletRequest): BulkResponse =
        bulk.change(request, TicketsController.MODULE, TicketsController.ENTITY) { item, set ->
            tickets.change(item.id, set, item::requireVersion).version
        }
}
