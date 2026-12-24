package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.CreateRole
import com.eolentislabs.eolent.identity.application.RolePosition
import com.eolentislabs.eolent.identity.application.RoleQueries
import com.eolentislabs.eolent.identity.application.RoleService
import com.eolentislabs.eolent.identity.application.UpdateRole
import com.eolentislabs.eolent.identity.domain.Role
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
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
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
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

/**
 * A role, as the API shows it: with its permissions (every tenant permission for the administrator role, those declared as
 * held by everyone for the Everyone role).
 */
public data class RoleResponse(
    val id: UUID,
    val name: String,
    val description: String?,
    // The JSON name is the property's own: a Kotlin `is` property would otherwise be read as `administrator` as well.
    @param:JsonProperty("isAdministrator") @get:JsonProperty("isAdministrator") val isAdministrator: Boolean,
    // The built-in Everyone role (hub ADR 0038): read-only, and held by every active user without an assignment.
    @param:JsonProperty("isEveryone") @get:JsonProperty("isEveryone") val isEveryone: Boolean,
    val permissions: List<String>,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The body of `identityRolesCreate`. */
public data class CreateRoleBody(
    @ApiRequired val name: String?,
    val description: String? = null,
)

/** The body of `identityRolesUpdate` (JSON Merge Patch): only what it describes; the handler reads the patch itself. */
public data class UpdateRoleBody(
    val name: String? = null,
    val description: String? = null,
)

/** The body of `identityRolesGrantsAdd`. */
public data class GrantPermissionsBody(
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    @ApiRequired val permissions: List<String>?,
)

/** The roles of the current tenant (hub `spec/permissions.md` section 2) and their grants. */
@RestController
public class RolesController(
    private val service: RoleService,
    private val queries: RoleQueries,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/roles")
    @EolentOperation("identityRolesList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun list(request: ListRequest): ListPage<RoleResponse> {
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.count().toLong() else null
        val page = queries.list(request.limit, after, ascending = !sort.descending)
        val permissions = queries.permissionsOf(page.items)
        val position = { r: RoleResponse -> listOf(r.createdAt.toString(), r.id.toString()) }
        return cursors.page(page.items.map { show(it, permissions) }, request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/roles")
    @EolentOperation("identityRolesCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateRoleBody,
        response: HttpServletResponse,
    ): RoleResponse {
        val role = service.create(CreateRole(body.name, body.description))
        response.setHeader("Location", "/api/v1/roles/${role.id}")
        return shown(role, response)
    }

    @GetMapping("/api/v1/roles/{roleId}")
    @EolentOperation("identityRolesGet")
    public fun get(
        @PathVariable roleId: String,
        response: HttpServletResponse,
    ): RoleResponse = shown(queries.get(id(roleId)), response)

    @PatchMapping("/api/v1/roles/{roleId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("identityRolesUpdate", ifMatch = true)
    public fun update(
        @PathVariable roleId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = UpdateRoleBody::class))])
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): RoleResponse {
        // JSON Merge Patch: an absent property is left alone, null clears it (the empty text, which a name fails), and a
        // value that is not text is invalid at its pointer. The precondition comes first: a stale If-Match is 412
        // whatever the body says.
        val notText = listOf("name", "description").filter { patch[it] != null && patch[it] !is String }
        val change = UpdateRole(name = text(patch, "name"), description = text(patch, "description"))
        val updated =
            service.update(id(roleId), change) {
                Versions.requireIfMatch(request, it.version)
                if (notText.isNotEmpty()) {
                    throw ValidationException(
                        notText.map { name ->
                            ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/$name"))
                        },
                    )
                }
            }
        return shown(updated, response)
    }

    @DeleteMapping("/api/v1/roles/{roleId}")
    @EolentOperation("identityRolesDelete")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun delete(
        @PathVariable roleId: String,
    ) {
        service.delete(id(roleId))
    }

    @PostMapping("/api/v1/roles/{roleId}/grants")
    @EolentOperation("identityRolesGrantsAdd")
    public fun grant(
        @PathVariable roleId: String,
        @RequestBody body: GrantPermissionsBody,
        response: HttpServletResponse,
    ): RoleResponse {
        val tenant = TenantContext.requireTenantId()
        // The caller gives only what it holds in the tenant (hub ADR 0011).
        val held = access.effectivePermissions(checkNotNull(TenantContext.currentCaller), tenant)
        return shown(service.grant(id(roleId), body.permissions, held), response)
    }

    @DeleteMapping("/api/v1/roles/{roleId}/grants/{permission}")
    @EolentOperation("identityRolesGrantsRemove")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun revoke(
        @PathVariable roleId: String,
        @PathVariable permission: String,
    ) {
        service.revoke(id(roleId), permission)
    }

    private fun shown(
        role: Role,
        response: HttpServletResponse,
    ): RoleResponse {
        Versions.setETag(response, role.version)
        return show(role, queries.permissionsOf(listOf(role)))
    }
}

private fun show(
    role: Role,
    permissions: Map<UUID, List<String>>,
): RoleResponse =
    RoleResponse(
        role.id,
        role.name,
        role.description,
        role.isAdministrator,
        role.isEveryone,
        permissions[role.id].orEmpty(),
        role.version,
        role.createdAt,
        role.updatedAt,
    )

private fun text(
    patch: Map<String, Any?>,
    name: String,
): String? =
    when {
        name !in patch -> null

        // JSON null clears: the empty text. A value that is not text never gets here (the update refuses it first).
        else -> patch[name] as? String ?: ""
    }

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

private fun position(values: List<String>): RolePosition =
    values
        .takeIf { it.size == 2 }
        ?.let { (createdAt, id) -> runCatching { RolePosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull() }
        ?: throw invalid("cursor")

private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))
