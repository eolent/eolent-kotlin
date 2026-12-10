package com.eolentislabs.eolent.tenants.api

import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import com.eolentislabs.eolent.tenants.application.AdministratorRequest
import com.eolentislabs.eolent.tenants.application.CreateTenant
import com.eolentislabs.eolent.tenants.application.TenantPosition
import com.eolentislabs.eolent.tenants.application.TenantQueries
import com.eolentislabs.eolent.tenants.application.TenantService
import com.eolentislabs.eolent.tenants.application.UpdateTenant
import com.eolentislabs.eolent.tenants.contracts.TenantAdministratorReport
import com.eolentislabs.eolent.tenants.domain.Tenant
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonInclude
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** A tenant, as the API shows it. */
public data class TenantResponse(
    val id: UUID,
    val slug: String,
    val name: String,
    /** `active` or `suspended`. */
    val status: String,
    val suspendedAt: Instant?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
    /** `active`, `invited` or `none`, in the list and the read of one tenant where a module holds the roles. */
    @field:JsonInclude(JsonInclude.Include.NON_NULL)
    val administrator: String? = null,
)

/** The first administrator named when a tenant is created. */
public data class AdministratorBody(
    @ApiRequired val email: String?,
)

/** The body of `tenantsTenantsCreate`. A missing property is null here and reported by the validation, item by item. */
public data class CreateTenantBody(
    @ApiRequired val slug: String?,
    @ApiRequired val name: String?,
    val administrator: AdministratorBody? = null,
)

/** The body of `tenantsTenantsUpdate` (JSON Merge Patch): only what it describes; the handler reads the patch itself. */
public data class UpdateTenantBody(
    val name: String? = null,
    val slug: String? = null,
)

/** The tenant operations of the manifest (`tenantsTenants*`). Tenants are host data: the operations use no tenant. */
@RestController
public class TenantsController(
    private val service: TenantService,
    private val queries: TenantQueries,
    private val cursors: ListCursors,
    private val administrators: ObjectProvider<TenantAdministratorReport>,
) {
    @GetMapping("/api/v1/tenants")
    @EolentOperation("tenantsTenantsList")
    @EolentList(filters = [ListFilter("status")], sortable = ["createdAt"], defaultSort = "-createdAt", searchable = true)
    public fun list(request: ListRequest): ListPage<TenantResponse> {
        // Newest first is the only order.
        val sort = request.sort.singleOrNull()
        if (sort == null || sort.property != "createdAt" || !sort.descending) throw invalidParameter("sort")
        val status = status(request)
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.count(status, request.search).toLong() else null
        val page = queries.list(request.limit, after, status, request.search)
        val position = { t: TenantResponse -> listOf(t.createdAt.toString(), t.id.toString()) }
        return cursors.page(withAdministrators(page.items.map(::show)), request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/tenants")
    @EolentOperation("tenantsTenantsCreate")
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateTenantBody,
        response: HttpServletResponse,
    ): TenantResponse {
        val tenant =
            service.create(
                CreateTenant(body.slug, body.name, body.administrator?.let { AdministratorRequest(it.email.orEmpty()) }),
            )
        response.setHeader("Location", "/api/v1/tenants/${tenant.id}")
        Versions.setETag(response, tenant.version)
        return show(tenant)
    }

    @GetMapping("/api/v1/tenants/{tenantId}")
    @EolentOperation("tenantsTenantsGet")
    public fun get(
        @PathVariable tenantId: String,
        response: HttpServletResponse,
    ): TenantResponse = withAdministrators(listOf(shown(queries.getRequired(id(tenantId)), response))).single()

    @PatchMapping("/api/v1/tenants/{tenantId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("tenantsTenantsUpdate", ifMatch = true)
    public fun update(
        @PathVariable tenantId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = UpdateTenantBody::class))])
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): TenantResponse {
        // JSON Merge Patch: an absent property is left alone; a value that is not text is invalid (the empty text fails
        // the validation). The precondition comes first: a stale If-Match is 412 whatever the body says.
        val change = UpdateTenant(name = text(patch, "name"), slug = text(patch, "slug"))
        val tenant = service.update(id(tenantId), change) { Versions.requireIfMatch(request, it.version) }
        return shown(tenant, response)
    }

    @PostMapping("/api/v1/tenants/{tenantId}/actions/suspend")
    @EolentOperation("tenantsTenantsSuspend")
    public fun suspend(
        @PathVariable tenantId: String,
        response: HttpServletResponse,
    ): TenantResponse = shown(service.suspend(id(tenantId)), response)

    @PostMapping("/api/v1/tenants/{tenantId}/actions/reactivate")
    @EolentOperation("tenantsTenantsReactivate")
    public fun reactivate(
        @PathVariable tenantId: String,
        response: HttpServletResponse,
    ): TenantResponse = shown(service.reactivate(id(tenantId)), response)

    // Only the two reads report it. A host without the module that holds the roles says nothing.
    private fun withAdministrators(tenants: List<TenantResponse>): List<TenantResponse> {
        val report = administrators.ifAvailable ?: return tenants
        val states = report.statesOf(tenants.map { it.id })
        return tenants.map { it.copy(administrator = states[it.id]?.apiName) }
    }
}

// filter[status]: none or both names mean every tenant; one name filters.
private fun status(request: ListRequest): TenantStatus? =
    request.equal["status"]
        .orEmpty()
        .map { TenantService.parseStatus(it.toString()) ?: throw invalidParameter("filter[status]") }
        .distinct()
        .singleOrNull()

// The cursor's position: the creation time and the id of the last tenant of the previous page.
private fun position(values: List<String>): TenantPosition {
    val parsed =
        values.takeIf { it.size == 2 }?.let { (createdAt, id) ->
            runCatching { TenantPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull()
        }
    return parsed ?: throw invalidParameter("cursor")
}

private fun shown(
    tenant: Tenant,
    response: HttpServletResponse,
): TenantResponse {
    Versions.setETag(response, tenant.version)
    return show(tenant)
}

private fun show(tenant: Tenant) =
    TenantResponse(
        tenant.id,
        tenant.slug,
        tenant.name,
        TenantService.statusName(tenant.status),
        tenant.suspendedAt,
        tenant.version,
        tenant.createdAt,
        tenant.updatedAt,
    )

private fun text(
    patch: Map<String, Any?>,
    name: String,
): String? = if (name !in patch) null else patch[name] as? String ?: ""

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    try {
        UUID.fromString(text).takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()
    } catch (_: IllegalArgumentException) {
        throw NotFoundException()
    }

private fun invalidParameter(name: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(name))
