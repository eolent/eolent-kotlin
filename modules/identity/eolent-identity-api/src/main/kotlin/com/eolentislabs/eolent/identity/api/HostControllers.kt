package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.CreateHostOperator
import com.eolentislabs.eolent.identity.application.HostOperatorService
import com.eolentislabs.eolent.identity.application.HostPosition
import com.eolentislabs.eolent.identity.application.HostQueries
import com.eolentislabs.eolent.identity.application.HostRoleService
import com.eolentislabs.eolent.identity.domain.HostOperator
import com.eolentislabs.eolent.identity.domain.HostRole
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonProperty
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID

/** A host operator, as the API shows it: with the host roles it holds. */
public data class HostOperatorResponse(
    val id: UUID,
    val issuer: String,
    val subject: String,
    val displayName: String?,
    val status: String,
    val roleIds: List<UUID>,
    val lastSeenAt: Instant?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A host role, as the API shows it: with its permissions (every host permission for the host administrator role). */
public data class HostRoleResponse(
    val id: UUID,
    val name: String,
    val description: String?,
    @param:JsonProperty("isAdministrator") @get:JsonProperty("isAdministrator") val isAdministrator: Boolean,
    val permissions: List<String>,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The body of `identityHostOperatorsCreate`. */
public data class CreateHostOperatorBody(
    @ApiRequired val issuer: String?,
    @ApiRequired val subject: String?,
    val displayName: String? = null,
)

/** The host permissions the caller holds: the "holds" of hub ADR 0011 for a host principal acting without a tenant. */
private fun held(access: AccessEvaluator): Set<PermissionName> =
    access.effectivePermissions(checkNotNull(TenantContext.currentCaller), null)

/** The operators of the deployment (hub ADR 0011): host-level, no tenant. */
@RestController
public class HostOperatorsController(
    private val service: HostOperatorService,
    private val queries: HostQueries,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/host/operators")
    @EolentOperation("identityHostOperatorsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun list(request: ListRequest): ListPage<HostOperatorResponse> {
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.countOperators().toLong() else null
        val page = queries.operators(request.limit, after, ascending = !sort.descending)
        val roles = queries.roleIdsOf(page.items)
        val position = { o: HostOperatorResponse -> listOf(o.createdAt.toString(), o.id.toString()) }
        return cursors.page(page.items.map { show(it, roles[it.id].orEmpty()) }, request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/host/operators")
    @EolentOperation("identityHostOperatorsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateHostOperatorBody,
        response: HttpServletResponse,
    ): HostOperatorResponse {
        val created = service.create(CreateHostOperator(body.issuer, body.subject, body.displayName))
        response.setHeader("Location", "/api/v1/host/operators/${created.id}")
        return shown(created, response)
    }

    @PostMapping("/api/v1/host/operators/{operatorId}/actions/disable")
    @EolentOperation("identityHostOperatorsDisable")
    public fun disable(
        @PathVariable operatorId: String,
        response: HttpServletResponse,
    ): HostOperatorResponse = shown(service.disable(id(operatorId), held(access)), response)

    @PostMapping("/api/v1/host/operators/{operatorId}/actions/enable")
    @EolentOperation("identityHostOperatorsEnable")
    public fun enable(
        @PathVariable operatorId: String,
        response: HttpServletResponse,
    ): HostOperatorResponse = shown(service.enable(id(operatorId), held(access)), response)

    @PutMapping("/api/v1/host/operators/{operatorId}/roles/{roleId}")
    @EolentOperation("identityHostOperatorsRolesAssign")
    public fun assign(
        @PathVariable operatorId: String,
        @PathVariable roleId: String,
        response: HttpServletResponse,
    ): HostOperatorResponse = shown(service.assign(id(operatorId), id(roleId), held(access)), response)

    @DeleteMapping("/api/v1/host/operators/{operatorId}/roles/{roleId}")
    @EolentOperation("identityHostOperatorsRolesUnassign")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun unassign(
        @PathVariable operatorId: String,
        @PathVariable roleId: String,
    ) {
        service.unassign(id(operatorId), id(roleId), held(access))
    }

    private fun shown(
        hostOperator: HostOperator,
        response: HttpServletResponse,
    ): HostOperatorResponse {
        Versions.setETag(response, hostOperator.version)
        return show(hostOperator, queries.roleIdsOf(listOf(hostOperator))[hostOperator.id].orEmpty())
    }
}

/** The host roles of the deployment and their grants (hub ADR 0011): host-level, no tenant. */
@RestController
public class HostRolesController(
    private val service: HostRoleService,
    private val queries: HostQueries,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/host/roles")
    @EolentOperation("identityHostRolesList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun list(request: ListRequest): ListPage<HostRoleResponse> {
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.countRoles().toLong() else null
        val page = queries.roles(request.limit, after, ascending = !sort.descending)
        val permissions = queries.permissionsOf(page.items)
        val position = { r: HostRoleResponse -> listOf(r.createdAt.toString(), r.id.toString()) }
        return cursors.page(page.items.map { show(it, permissions[it.id].orEmpty()) }, request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/host/roles")
    @EolentOperation("identityHostRolesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateRoleBody,
        response: HttpServletResponse,
    ): HostRoleResponse {
        val role = service.create(body.name, body.description)
        response.setHeader("Location", "/api/v1/host/roles/${role.id}")
        return shown(role, response)
    }

    @DeleteMapping("/api/v1/host/roles/{roleId}")
    @EolentOperation("identityHostRolesDelete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable roleId: String,
    ) {
        service.delete(id(roleId))
    }

    @PostMapping("/api/v1/host/roles/{roleId}/grants")
    @EolentOperation("identityHostRolesGrantsAdd")
    public fun grant(
        @PathVariable roleId: String,
        @RequestBody body: GrantPermissionsBody,
        response: HttpServletResponse,
    ): HostRoleResponse = shown(service.grant(id(roleId), body.permissions, held(access)), response)

    @DeleteMapping("/api/v1/host/roles/{roleId}/grants/{permission}")
    @EolentOperation("identityHostRolesGrantsRemove")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun revoke(
        @PathVariable roleId: String,
        @PathVariable permission: String,
    ) {
        service.revoke(id(roleId), permission)
    }

    private fun shown(
        role: HostRole,
        response: HttpServletResponse,
    ): HostRoleResponse {
        Versions.setETag(response, role.version)
        return show(role, queries.permissionsOf(listOf(role))[role.id].orEmpty())
    }
}

private fun show(
    o: HostOperator,
    roleIds: List<UUID>,
): HostOperatorResponse =
    HostOperatorResponse(
        o.id,
        o.issuer,
        o.subject,
        o.displayName,
        o.status.apiName,
        roleIds,
        o.lastSeenAt,
        o.version,
        o.createdAt,
        o.updatedAt,
    )

private fun show(
    role: HostRole,
    permissions: List<String>,
): HostRoleResponse =
    HostRoleResponse(role.id, role.name, role.description, role.isAdministrator, permissions, role.version, role.createdAt, role.updatedAt)

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

private fun position(values: List<String>): HostPosition =
    values
        .takeIf { it.size == 2 }
        ?.let { (createdAt, id) -> runCatching { HostPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull() }
        ?: throw invalid("cursor")

private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))
