package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.ContentTranslations
import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.data.TranslatedRecords
import com.eolentislabs.eolent.files.api.FileItem
import com.eolentislabs.eolent.files.api.RecordFilesApi
import com.eolentislabs.eolent.files.application.FileOwner
import com.eolentislabs.eolent.files.application.RecordWithFiles
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.json.JsonField
import com.eolentislabs.eolent.kernel.outbox.Outbox
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.ContentLanguageParameter
import com.eolentislabs.eolent.web.api.EolentContentLanguage
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonInclude
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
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

/** A widget, as the API represents it (hub spec/api-conventions.md section 4). */
data class Widget(
    val id: UUID,
    val name: String,
    /** A JSON field (hub spec/api-conventions.md section 4): an object of any shape. */
    val attributes: JsonField?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** The texts of the other content languages; absent in a list. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val translations: Map<String, Map<String, String>>? = null,
    /** The texts of the language a read asked for. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val localized: Map<String, String>? = null,
)

/** A widget in a list: without the JSON field, which only the read of one widget returns. */
data class WidgetListItem(
    val id: UUID,
    val name: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** The texts of the language a list asked for. */
    @get:JsonInclude(JsonInclude.Include.NON_NULL)
    val localized: Map<String, String>? = null,
)

/** A widget as it is stored: tenant-scoped, with the version the API shows as its ETag and a lock for lost updates. */
@Entity
@Table(name = "widget")
open class WidgetRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var name: String = "",
    @field:Column open var attributes: JsonField? = null,
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    // Two changes from one ETag: the second commit finds the row changed and is refused (412).
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    // Open, like every member of an entity, so Hibernate can make lazy proxies of it.
    open fun toWidget(): Widget = Widget(id, name, attributes, etag, createdAt, updatedAt)
}

/** The widgets of the current tenant, in the database: a widget of another tenant does not exist for the caller. */
@RestController
@Suppress("TooManyFunctions") // The operations of the sample entity and what each shows.
class WidgetsController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
    private val translations: ContentTranslations,
) {
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    @GetMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsList")
    // The default order is immutable: a widget renamed while a client pages under it does not
    // move to a later page and appear twice (the hub's suite renames widgets while it pages).
    @EolentList(
        sortable = ["name", "createdAt"],
        defaultSort = "createdAt",
        filters = [ListFilter("name")],
        searchable = true,
        translated = true,
    )
    fun list(
        request: ListRequest,
        servletRequest: HttpServletRequest,
    ): ListPage<WidgetListItem> {
        val order =
            request.sort
                .map { key ->
                    val by: Comparator<Widget> = if (key.property == "name") compareBy { it.name } else compareBy { it.createdAt }
                    if (key.descending) by.reversed() else by
                }.reduce { a, b -> a.then(b) }
                .then(compareBy { it.id })
        // A sample: the tenant's widgets are few, so they are read whole and ordered here.
        val all = unitOfWork.run { em.createQuery("select w from WidgetRow w", WidgetRow::class.java).resultList.map { it.toWidget() } }
        // The search finds the main text and the texts of the offered languages; the order and the filters use the main one.
        val found = request.search?.let { text -> unitOfWork.run { translations.matching(TRANSLATED, text) } }.orEmpty()
        val matching =
            all
                .filter { w -> request.equal["name"]?.contains(w.name) ?: true }
                .filter { w -> request.search?.let { w.name.contains(it, ignoreCase = true) || w.id in found } ?: true }
                .sortedWith(order)
        // The position is the sort values of the last widget of the previous page, so the next page goes on from there
        // even when that widget has since changed or no longer matches.
        val anchor =
            request.after.takeIf { it.size == POSITION }?.let { (name, createdAt, id) ->
                Widget(UUID.fromString(id), name, null, "", Instant.parse(createdAt), Instant.EPOCH)
            }
        val rest = if (anchor == null) matching else matching.filter { order.compare(it, anchor) > 0 }
        val total = if (request.includeTotal) matching.size.toLong() else null
        val position = { w: Widget -> listOf(w.name, w.createdAt.toString(), w.id.toString()) }
        val language = ContentLanguageParameter.read(servletRequest)
        val more = rest.size > request.limit
        val shown = unitOfWork.run { localized(rest.take(request.limit), language) }
        val page = cursors.page(shown, request, more, position, total)
        return ListPage(
            page.items.map { WidgetListItem(it.id, it.name, it.version, it.createdAt, it.updatedAt, it.localized) },
            page.nextCursor,
            page.totalCount,
        )
    }

    @PostMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsCreate", idempotent = true)
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Widget {
        val name = name(body)
        val attributes = attributes(body)
        val now = now()
        val widget = unitOfWork.run { outbox -> shownWithTexts(add(outbox, name, now, attributes, body)) }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/widgets/${widget.id}")
        Versions.setETag(response, widget.version)
        return widget
    }

    @GetMapping("/api/v1/widgets/{widgetId}")
    @EolentOperation("widgetsWidgetsGet")
    @EolentContentLanguage
    fun get(
        @PathVariable widgetId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Widget {
        val language = ContentLanguageParameter.read(request)
        val widget = unitOfWork.run { localized(listOf(shownWithTexts(find(widgetId).toWidget())), language).single() }
        Versions.setETag(response, widget.version)
        return widget
    }

    @PatchMapping("/api/v1/widgets/{widgetId}", consumes = ["application/merge-patch+json"])
    @EolentOperation("widgetsWidgetsUpdate", ifMatch = true)
    fun update(
        @PathVariable widgetId: String,
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): Widget {
        val changed =
            unitOfWork.run { outbox ->
                val row = find(widgetId)
                Versions.requireIfMatch(request, row.etag)
                val before = shown(row)
                if ("name" in patch) row.name = name(patch)
                // A JSON value is replaced as a whole, and null clears it (JSON Merge Patch).
                if ("attributes" in patch) row.attributes = attributes(patch)
                row.etag = UUID.randomUUID().toString()
                row.updatedAt = now()
                // A change of a text alone is a change of the widget too: the version above, the audit entry and the event.
                val texts = translations.apply(TRANSLATED, row.id, patch)
                val changes = AuditChanges.between(before, shown(row)) + texts
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), changes)
                shownWithTexts(row.toWidget())
            }
        Versions.setETag(response, changed.version)
        return changed
    }

    @DeleteMapping("/api/v1/widgets/{widgetId}")
    @EolentOperation("widgetsWidgetsDelete", ifMatch = true)
    fun delete(
        @PathVariable widgetId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) {
        unitOfWork.run { outbox ->
            val row = find(widgetId)
            Versions.requireIfMatch(request, row.etag)
            audit.recordChange(outbox, MODULE, ENTITY, AuditKind.DELETE, row.id.toString(), AuditChanges.between(shown(row), null))
            // The files of the widget go with it, in this unit of work (the files module's deletion handler).
            em.remove(row)
        }
        response.status = NO_CONTENT
    }

    // The change set of a widget: what the API shows, less the version and the time of the change, which every change
    // changes.

    /** Whether a widget of the current tenant has this name; inside a unit of work. */
    fun exists(name: String): Boolean =
        em
            .createQuery("select count(w) from WidgetRow w where w.name = :name", Long::class.javaObjectType)
            .setParameter("name", name)
            .singleResult > 0

    /**
     * Adds a widget in the current tenant within the caller's unit of work: its row, its audit entry and the event
     * widgets.widget.created (subject: the widget's id), which the webhooks category delivers. The conformance jobs and
     * the incoming webhook create widgets this way too.
     */
    fun add(
        outbox: Outbox,
        name: String,
        now: Instant = now(),
        attributes: JsonField? = null,
        body: Map<String, Any?> = emptyMap(),
    ): Widget {
        val row = WidgetRow(ids.next(), name, attributes, UUID.randomUUID().toString(), now, now).also(em::persist)
        val changes = AuditChanges.between(null, shown(row)) + translations.apply(TRANSLATED, row.id, body)
        audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), changes)
        outbox.publish("widgets.widget.created", mapOf("id" to row.id.toString(), "name" to name), row.id.toString())
        return row.toWidget()
    }

    // The widget as a read of one and the answers of the writes show it.
    private fun shownWithTexts(widget: Widget): Widget = widget.copy(translations = translations.read(TRANSLATED, widget.id))

    private fun localized(
        widgets: List<Widget>,
        language: String?,
    ): List<Widget> {
        if (language == null) return widgets
        val names = widgets.associate { it.id to it.name }
        val texts = translations.localize(TRANSLATED, widgets.map { it.id }, language) { mapOf("name" to names[it]) }
        return widgets.map { it.copy(localized = texts[it.id]) }
    }

    private fun shown(row: WidgetRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("name", row.name)
            .put("createdAt", row.createdAt.toString())
            .apply { row.attributes?.let { set("attributes", it.audited()) } }

    private fun find(id: String): WidgetRow =
        runCatching { UUID.fromString(id) }.getOrNull()?.let { em.find(WidgetRow::class.java, it) } ?: throw NotFoundException()

    // Absent or null for none; an object of at most MAX_ATTRIBUTES characters otherwise.
    private fun attributes(body: Map<String, Any?>): JsonField? = JsonField.read(body["attributes"], "/attributes", MAX_ATTRIBUTES)

    private fun name(body: Map<String, Any?>): String {
        val name = body["name"]
        val problem =
            when {
                name == null -> PlatformErrors.Items.REQUIRED
                name !is String -> PlatformErrors.Items.INVALID
                name.isBlank() -> PlatformErrors.Items.REQUIRED
                name.length > MAX_NAME -> PlatformErrors.Items.TOO_LONG
                else -> null
            }
        if (problem != null) throw ValidationException(listOf(ValidationItem(problem, ProblemLocation.Pointer("/name"))))
        return name as String
    }

    private companion object {
        const val MODULE = "widgets"
        const val ENTITY = "Widget"
        const val TRANSLATED = "Widgets.Widget"
        const val CREATED = 201
        const val NO_CONTENT = 204
        const val MAX_NAME = 200
        const val MAX_ATTRIBUTES = 5000
        const val POSITION = 3
    }
}

/**
 * The files of a widget (hub `spec/files.md`): the files module does the work; this controller says which record they
 * belong to (it must exist in the current tenant) and the manifest says who may (Read lists and downloads, Update adds
 * and removes).
 */
@RestController
class WidgetFilesController(
    private val files: RecordFilesApi,
    private val em: EntityManager,
    private val unitOfWork: UnitOfWork,
) {
    @GetMapping("/api/v1/widgets/{widgetId}/files")
    @EolentOperation("widgetsWidgetFilesList")
    @EolentList(sortable = ["createdAt", "name", "size"], defaultSort = "-createdAt")
    fun list(
        @PathVariable widgetId: String,
        request: ListRequest,
    ): ListPage<FileItem> = files.list(owner(widgetId), request)

    @PostMapping("/api/v1/widgets/{widgetId}/files")
    @EolentOperation("widgetsWidgetFilesCreate")
    fun create(
        @PathVariable widgetId: String,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ) = files.upload(owner(widgetId), request, response)

    @DeleteMapping("/api/v1/widgets/{widgetId}/files/{fileId}")
    @EolentOperation("widgetsWidgetFilesDelete")
    fun delete(
        @PathVariable widgetId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.remove(owner(widgetId), fileId, response)

    @GetMapping("/api/v1/widgets/{widgetId}/files/{fileId}/content")
    @EolentOperation("widgetsWidgetFilesDownload")
    fun download(
        @PathVariable widgetId: String,
        @PathVariable fileId: String,
        response: HttpServletResponse,
    ) = files.download(owner(widgetId), fileId, response)

    // A record of another tenant does not exist for the caller: the lookup is under the tenant filter.
    private fun owner(widgetId: String): FileOwner {
        val id = runCatching { UUID.fromString(widgetId) }.getOrNull() ?: throw NotFoundException()
        if (unitOfWork.run { em.find(WidgetRow::class.java, id) } == null) throw NotFoundException()
        return FileOwner("Widgets.Widget", id)
    }
}

/** The widgets have files: they go with the row. */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class WidgetFilesConfiguration {
    @Bean
    fun widgetsWithFiles(): RecordWithFiles = RecordWithFiles(WidgetRow::class.java, "Widgets.Widget") { (it as WidgetRow).id }
}

private const val MAX_TRANSLATED_NAME = 200

/** The names of widgets are translated (hub `spec/content-languages.md`). */
@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
class WidgetTranslationsConfiguration {
    @Bean
    fun widgetTranslations(): TranslatedRecords =
        TranslatedRecords("Widgets.Widget", WidgetRow::class.java, mapOf("name" to MAX_TRANSLATED_NAME)) { (it as WidgetRow).id }
}
