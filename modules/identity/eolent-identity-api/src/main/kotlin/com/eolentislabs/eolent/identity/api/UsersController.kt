package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.AwaitingMove
import com.eolentislabs.eolent.identity.application.InviteUser
import com.eolentislabs.eolent.identity.application.PrincipalFilter
import com.eolentislabs.eolent.identity.application.PrincipalPosition
import com.eolentislabs.eolent.identity.application.RoleAssignments
import com.eolentislabs.eolent.identity.application.TenantAdministratorInvitations
import com.eolentislabs.eolent.identity.application.UserQueries
import com.eolentislabs.eolent.identity.application.UserService
import com.eolentislabs.eolent.identity.domain.Principal
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.errors.NotFoundException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.errors.ValidationItem
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListFilter
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.Versions
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.openapi.ApiRequired
import com.eolentislabs.eolent.web.security.EolentOperation
import com.fasterxml.jackson.annotation.JsonSetter
import com.fasterxml.jackson.annotation.Nulls
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** A user, as the API shows it, with the ids of the roles it holds. */
public data class UserResponse(
    val id: UUID,
    val email: String,
    val displayName: String?,
    val status: String,
    val source: String,
    val roleIds: List<UUID>,
    /** True for a user still bound to the former issuer while the deployment's rule for a change of provider is on. */
    val awaitingMove: Boolean,
    val lastSeenAt: Instant?,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** The body of `identityUsersInvite`. */
public data class InviteUserBody(
    @ApiRequired val email: String?,
    val displayName: String? = null,
    // A null or empty id is refused where it stands (400 at /roleIds/<index>), never handed on as a null.
    @param:JsonSetter(contentNulls = Nulls.FAIL)
    val roleIds: List<UUID>? = null,
)

/** The body of `identityUsersResetSignIn`; without an `email` the user keeps its address. */
public data class ResetSignInBody(
    val email: String? = null,
)

/** The body of `identityUsersUpdate` (JSON Merge Patch): only what it describes; the handler reads the patch itself. */
public data class UpdateUserBody(
    val displayName: String? = null,
)

/** The body of `identityTenantAdministratorsInvite`. */
public data class InviteAdministratorBody(
    @ApiRequired val email: String?,
)

/** The users of the current tenant and the roles they hold (hub `spec/permissions.md` section 2). */
@RestController
public class UsersController(
    private val users: UserService,
    private val assignments: RoleAssignments,
    private val queries: UserQueries,
    private val access: AccessEvaluator,
    private val cursors: ListCursors,
    private val properties: IdentityProperties,
) {
    @GetMapping("/api/v1/users")
    @EolentOperation("identityUsersList")
    @EolentList(
        filters = [ListFilter("status"), ListFilter("awaitingMove")],
        sortable = ["createdAt"],
        defaultSort = "-createdAt",
        searchable = true,
    )
    public fun list(request: ListRequest): ListPage<UserResponse> {
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val filter = PrincipalFilter(statuses(request), request.search, awaitingMove(request, queries))
        val waiting = queries.awaitingIssuer()
        val total = if (request.includeTotal) queries.count(filter).toLong() else null
        val page = queries.list(request.limit, after, ascending = !sort.descending, filter)
        val roles = queries.roleIdsOf(page.items)
        val position = { u: UserResponse -> listOf(u.createdAt.toString(), u.id.toString()) }
        return cursors.page(page.items.map { show(it, roles, waiting) }, request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/users")
    @EolentOperation("identityUsersInvite", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun invite(
        @RequestBody body: InviteUserBody,
        response: HttpServletResponse,
    ): UserResponse {
        val user = users.invite(InviteUser(body.email, body.displayName, body.roleIds), held())
        response.setHeader("Location", "/api/v1/users/${user.id}")
        return shown(user, response)
    }

    @GetMapping("/api/v1/users/{userId}")
    @EolentOperation("identityUsersGet")
    public fun get(
        @PathVariable userId: String,
        response: HttpServletResponse,
    ): UserResponse = shown(queries.get(id(userId)), response)

    @PatchMapping("/api/v1/users/{userId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("identityUsersUpdate", ifMatch = true)
    public fun update(
        @PathVariable userId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = UpdateUserBody::class))])
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): UserResponse {
        // JSON Merge Patch: an absent display name is left alone, null clears it, a value that is not text is invalid at
        // its pointer. The precondition comes first: a stale If-Match is 412 whatever the body says.
        val value = patch["displayName"]
        val name = if ("displayName" !in patch) null else value as? String ?: ""
        val updated =
            users.update(id(userId), name) {
                Versions.requireIfMatch(request, it.version)
                if (value != null && value !is String) {
                    throw ValidationException(listOf(ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer("/displayName"))))
                }
            }
        return shown(updated, response)
    }

    @PostMapping("/api/v1/users/{userId}/actions/disable")
    @EolentOperation("identityUsersDisable")
    public fun disable(
        @PathVariable userId: String,
        response: HttpServletResponse,
    ): UserResponse = shown(users.disable(id(userId), held()), response)

    @PostMapping("/api/v1/users/{userId}/actions/enable")
    @EolentOperation("identityUsersEnable")
    public fun enable(
        @PathVariable userId: String,
        response: HttpServletResponse,
    ): UserResponse = shown(users.enable(id(userId), held()), response)

    @PostMapping("/api/v1/users/{userId}/actions/reset-sign-in")
    @EolentOperation("identityUsersResetSignIn")
    // Naming any response drops springdoc's own 200: it is named here with the user's representation.
    @ApiResponse(
        responseCode = "200",
        content = [Content(mediaType = "application/json", schema = Schema(implementation = UserResponse::class))],
    )
    @ApiResponse(
        responseCode = "409",
        description =
            "Problem details: Identity.Users.ResetSelf (the caller is the user), Identity.Users.ResetDisabled (the user is disabled), " +
                "Identity.Roles.LastAdministrator (the user is the last active administrator) or " +
                "Identity.Users.EmailTaken (the new address belongs to another user of the tenant).",
        content = [Content(mediaType = "application/problem+json", schema = Schema(ref = "#/components/schemas/Problem"))],
    )
    public fun resetSignIn(
        @PathVariable userId: String,
        @RequestBody(required = false) body: ResetSignInBody?,
        response: HttpServletResponse,
    ): UserResponse {
        val id = id(userId)
        val caller = checkNotNull(TenantContext.currentCaller)
        // Grants from an external source are not in the roles the module keeps: the user's own permissions count too.
        val external =
            if (properties.externalGrants.enabled) {
                access.effectivePermissions(
                    Caller(PrincipalKind.USER, id, TenantContext.requireTenantId()),
                    TenantContext.requireTenantId(),
                )
            } else {
                emptySet()
            }
        return shown(users.resetSignIn(id, body?.email, caller.id, held(), external), response)
    }

    @PutMapping("/api/v1/users/{userId}/roles/{roleId}")
    @EolentOperation("identityUsersRolesAssign")
    public fun assign(
        @PathVariable userId: String,
        @PathVariable roleId: String,
        response: HttpServletResponse,
    ): UserResponse = shown(assignments.assign(id(userId), id(roleId), held()), response)

    @DeleteMapping("/api/v1/users/{userId}/roles/{roleId}")
    @EolentOperation("identityUsersRolesUnassign")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun unassign(
        @PathVariable userId: String,
        @PathVariable roleId: String,
    ) {
        assignments.unassign(id(userId), id(roleId), held())
    }

    // The caller gives only what it holds in the tenant (hub ADR 0011).
    private fun held(): Set<PermissionName> =
        access.effectivePermissions(checkNotNull(TenantContext.currentCaller), TenantContext.requireTenantId())

    private fun shown(
        user: Principal,
        response: HttpServletResponse,
    ): UserResponse {
        Versions.setETag(response, user.version)
        return show(user, queries.roleIdsOf(listOf(user)), queries.awaitingIssuer())
    }
}

/** The host's one act in a tenant: inviting its administrator (hub ADR 0011). Host-level: it names the tenant in its path. */
@RestController
public class TenantAdministratorsController(
    private val invitations: TenantAdministratorInvitations,
) {
    @PostMapping("/api/v1/tenants/{tenantId}/administrators")
    @EolentOperation("identityTenantAdministratorsInvite")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun invite(
        @PathVariable tenantId: String,
        @RequestBody body: InviteAdministratorBody,
    ) {
        invitations.invite(id(tenantId), body.email)
    }
}

private fun show(
    user: Principal,
    roles: Map<UUID, List<UUID>>,
    awaitingIssuer: String?,
): UserResponse =
    UserResponse(
        user.id,
        user.email,
        user.displayName,
        user.status.apiName,
        user.source,
        roles[user.id].orEmpty(),
        awaitingIssuer != null && user.issuer == awaitingIssuer,
        user.lastSeenAt,
        user.version,
        user.createdAt,
        user.updatedAt,
    )

// filter[status]: one or more of invited, active, disabled; none is every user.
private fun statuses(request: ListRequest): Set<PrincipalStatus> =
    request.equal["status"]
        .orEmpty()
        .map { PrincipalStatus.of(it.toString()) ?: throw invalid("filter[status]") }
        .toSet()

// filter[awaitingMove]: true lists the users who wait for a move, false the others; while no rule is on, nobody waits.
private fun awaitingMove(
    request: ListRequest,
    queries: UserQueries,
): AwaitingMove? =
    request.equal["awaitingMove"]?.singleOrNull()?.toString()?.let {
        AwaitingMove(queries.awaitingIssuer(), it.toBooleanStrictOrNull() ?: throw invalid("filter[awaitingMove]"))
    }

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

private fun position(values: List<String>): PrincipalPosition =
    values
        .takeIf { it.size == 2 }
        ?.let { (createdAt, id) -> runCatching { PrincipalPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull() }
        ?: throw invalid("cursor")

private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))
