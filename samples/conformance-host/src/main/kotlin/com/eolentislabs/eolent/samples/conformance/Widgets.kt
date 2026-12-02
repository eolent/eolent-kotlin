package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.data.TenantScopedEntity
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.audit.AuditChanges
import com.eolentislabs.eolent.kernel.audit.AuditKind
import com.eolentislabs.eolent.kernel.audit.AuditTrail
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import com.eolentislabs.eolent.web.security.TenantFeatures
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EntityManager
import jakarta.persistence.Id
import jakarta.persistence.Table
import jakarta.persistence.Version
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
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
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A widget as it is stored: tenant-scoped, with the version the API shows as its ETag and a lock for lost updates. */
@Entity
@Table(name = "widget")
open class WidgetRow(
    @field:Id open var id: UUID = UUID(0, 0),
    @field:Column(nullable = false, length = 200) open var name: String = "",
    @field:Column(nullable = false, length = 64) open var etag: String = "",
    @field:Column(name = "created_at", nullable = false) open var createdAt: Instant = Instant.EPOCH,
    @field:Column(name = "updated_at", nullable = false) open var updatedAt: Instant = Instant.EPOCH,
) : TenantScopedEntity() {
    // Two changes from one ETag: the second commit finds the row changed and is refused (412).
    @field:Version
    @field:Column(name = "lock_version", nullable = false)
    open var lockVersion: Long = 0

    fun toWidget(): Widget = Widget(id, name, etag, createdAt, updatedAt)
}

/** The widgets of the current tenant, in the database: a widget of another tenant does not exist for the caller. */
@RestController
class WidgetsController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
    private val unitOfWork: UnitOfWork,
    private val em: EntityManager,
    private val audit: AuditTrail,
) {
    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    @GetMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsList")
    // The default order is immutable: a widget renamed while a client pages under it does not
    // move to a later page and appear twice (the hub's suite renames widgets while it pages).
    @EolentList(sortable = ["name", "createdAt"], defaultSort = "createdAt", filters = [ListFilter("name")])
    fun list(request: ListRequest): ListPage<Widget> {
        val order =
            request.sort
                .map { key ->
                    val by: Comparator<Widget> = if (key.property == "name") compareBy { it.name } else compareBy { it.createdAt }
                    if (key.descending) by.reversed() else by
                }.reduce { a, b -> a.then(b) }
                .then(compareBy { it.id })
        // A sample: the tenant's widgets are few, so they are read whole and ordered here.
        val all = unitOfWork.run { em.createQuery("select w from WidgetRow w", WidgetRow::class.java).resultList.map { it.toWidget() } }
        val matching = all.filter { w -> request.equal["name"]?.contains(w.name) ?: true }.sortedWith(order)
        // The position is the sort values of the last widget of the previous page, so the next page goes on from there
        // even when that widget has since changed or no longer matches.
        val anchor =
            request.after.takeIf { it.size == POSITION }?.let { (name, createdAt, id) ->
                Widget(UUID.fromString(id), name, "", Instant.parse(createdAt), Instant.EPOCH)
            }
        val rest = if (anchor == null) matching else matching.filter { order.compare(it, anchor) > 0 }
        val total = if (request.includeTotal) matching.size.toLong() else null
        val position = { w: Widget -> listOf(w.name, w.createdAt.toString(), w.id.toString()) }
        return cursors.page(rest.take(request.limit), request, rest.size > request.limit, position, total)
    }

    @PostMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsCreate", idempotent = true)
    fun create(
        @RequestBody body: Map<String, Any?>,
        response: HttpServletResponse,
    ): Widget {
        val name = name(body)
        val now = now()
        val widget =
            unitOfWork.run { outbox ->
                val row = WidgetRow(ids.next(), name, UUID.randomUUID().toString(), now, now).also(em::persist)
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.CREATE, row.id.toString(), AuditChanges.between(null, shown(row)))
                row.toWidget()
            }
        response.status = CREATED
        response.setHeader("Location", "/api/v1/widgets/${widget.id}")
        Versions.setETag(response, widget.version)
        return widget
    }

    @GetMapping("/api/v1/widgets/{widgetId}")
    @EolentOperation("widgetsWidgetsGet")
    fun get(
        @PathVariable widgetId: String,
        response: HttpServletResponse,
    ): Widget {
        val widget = unitOfWork.run { find(widgetId).toWidget() }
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
                row.etag = UUID.randomUUID().toString()
                row.updatedAt = now()
                audit.recordChange(outbox, MODULE, ENTITY, AuditKind.UPDATE, row.id.toString(), AuditChanges.between(before, shown(row)))
                row.toWidget()
            }
        Versions.setETag(response, changed.version)
        return changed
    }

    // The change set of a widget: what the API shows, less the version and the time of the change, which every change
    // changes.
    private fun shown(row: WidgetRow): ObjectNode =
        JsonNodeFactory.instance
            .objectNode()
            .put("id", row.id.toString())
            .put("name", row.name)
            .put("createdAt", row.createdAt.toString())

    private fun find(id: String): WidgetRow =
        runCatching { UUID.fromString(id) }.getOrNull()?.let { em.find(WidgetRow::class.java, it) } ?: throw NotFoundException()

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
        const val CREATED = 201
        const val MAX_NAME = 200
        const val POSITION = 3
    }
}

/** `GET /api/v1/me/access` (spec/permissions.md section 4): what the caller may do in the resolved tenant. */
@RestController
class AccessController(
    private val access: AccessEvaluator,
    private val modules: ModuleSet,
    private val tenants: TenantDirectory,
    private val tenantFeatures: ObjectProvider<TenantFeatures>,
) {
    @GetMapping("/api/v1/me/access")
    @EolentOperation("identityMeAccessGet", authenticated = true)
    fun me(response: HttpServletResponse): Map<String, Any?> {
        val tenantId = TenantContext.requireTenantId()
        val caller = checkNotNull(TenantContext.currentCaller)
        response.setHeader("Cache-Control", "private, no-store")
        return mapOf(
            "tenantId" to tenantId.toString(),
            "tenantName" to tenants.findById(tenantId)?.name,
            // What the request checks apply in this tenant: a switched host principal's too, and the tenant's overrides.
            "permissions" to access.effectivePermissions(caller, tenantId).map { it.toString() }.sorted(),
            "features" to
                modules.features
                    .effective(tenantFeatures.getIfAvailable { TenantFeatures.NONE }.overrides(tenantId))
                    .map { (name, value) -> name.toString() to value.toString() }
                    .toMap(),
        )
    }
}
