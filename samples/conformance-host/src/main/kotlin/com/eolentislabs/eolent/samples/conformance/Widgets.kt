package com.eolentislabs.eolent.samples.conformance

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.ids.IdGenerator
import com.eolentislabs.eolent.kernel.modules.ModuleSet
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
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.time.Clock
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** A widget, as the API represents it (hub spec/api-conventions.md section 4). */
data class Widget(
    val id: UUID,
    val name: String,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The widgets, in memory, one collection per tenant: a widget of another tenant does not exist for the caller. */
@RestController
class WidgetsController(
    private val ids: IdGenerator,
    private val clock: Clock,
    private val cursors: ListCursors,
) {
    private val byTenant = ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Widget>>()

    private fun widgets(): ConcurrentHashMap<UUID, Widget> =
        byTenant.computeIfAbsent(TenantContext.requireTenantId()) { ConcurrentHashMap() }

    private fun now(): Instant = clock.instant().truncatedTo(ChronoUnit.MICROS)

    @GetMapping("/api/v1/widgets")
    @EolentOperation("widgetsWidgetsList")
    @EolentList(sortable = ["name", "createdAt"], defaultSort = "name", filters = [ListFilter("name")])
    fun list(request: ListRequest): ListPage<Widget> {
        val order =
            request.sort
                .map { key ->
                    val by: Comparator<Widget> = if (key.property == "name") compareBy { it.name } else compareBy { it.createdAt }
                    if (key.descending) by.reversed() else by
                }.reduce { a, b -> a.then(b) }
                .then(compareBy { it.id })
        val matching = widgets().values.filter { w -> request.equal["name"]?.contains(w.name) ?: true }.sortedWith(order)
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
        val widget = Widget(ids.next(), name, UUID.randomUUID().toString(), now, now)
        widgets()[widget.id] = widget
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
        val widget = find(widgetId)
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
        val current = find(widgetId)
        Versions.requireIfMatch(request, current.version)
        val changed =
            current.copy(
                name = if ("name" in patch) name(patch) else current.name,
                version = UUID.randomUUID().toString(),
                updatedAt = now(),
            )
        // The version is checked again as the value is replaced, so two changes from one version cannot both win.
        if (!widgets().replace(current.id, current, changed)) Versions.requireIfMatch(request, find(widgetId).version)
        Versions.setETag(response, changed.version)
        return changed
    }

    private fun find(id: String): Widget =
        runCatching { UUID.fromString(id) }.getOrNull()?.let { widgets()[it] } ?: throw NotFoundException()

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
