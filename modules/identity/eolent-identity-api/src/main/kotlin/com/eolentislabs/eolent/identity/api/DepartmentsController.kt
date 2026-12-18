package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.DepartmentPosition
import com.eolentislabs.eolent.identity.application.DepartmentQueries
import com.eolentislabs.eolent.identity.application.DepartmentService
import com.eolentislabs.eolent.identity.application.UpdateDepartment
import com.eolentislabs.eolent.identity.domain.Department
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
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody

/** A department, as the API shows it. */
public data class DepartmentResponse(
    val id: UUID,
    val name: String,
    // The JSON name is the property's own: a Kotlin `is` property would otherwise be read as `active`.
    @param:JsonProperty("isActive") @get:JsonProperty("isActive") val isActive: Boolean,
    val version: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** A department in the list of the caller's own departments. */
public data class MyDepartmentResponse(
    val id: UUID,
    val name: String,
)

/** The body of `identityMeDepartmentsList`. */
public data class MyDepartmentListResponse(
    val items: List<MyDepartmentResponse>,
)

/** A member of a department. */
public data class DepartmentMemberResponse(
    val id: UUID,
    val email: String,
    val displayName: String?,
)

/** The body of `identityDepartmentsMembersList`. */
public data class DepartmentMemberListResponse(
    val items: List<DepartmentMemberResponse>,
)

/** The body of `identityDepartmentsCreate`. */
public data class CreateDepartmentBody(
    @ApiRequired val name: String?,
)

/** The body of `identityDepartmentsUpdate` (JSON Merge Patch): only what it describes; the handler reads the patch itself. */
public data class UpdateDepartmentBody(
    val name: String? = null,
    @param:JsonProperty("isActive") @get:JsonProperty("isActive") val isActive: Boolean? = null,
)

/** The departments of the current tenant and their members (hub ADR 0034, `spec/record-access.md` section 5). */
@RestController
public class DepartmentsController(
    private val service: DepartmentService,
    private val queries: DepartmentQueries,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/departments")
    @EolentOperation("identityDepartmentsList")
    @EolentList(sortable = ["createdAt"], defaultSort = "-createdAt")
    public fun list(request: ListRequest): ListPage<DepartmentResponse> {
        val sort = request.sort.singleOrNull() ?: throw invalid("sort")
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.count().toLong() else null
        val page = queries.list(request.limit, after, ascending = !sort.descending)
        val position = { r: DepartmentResponse -> listOf(r.createdAt.toString(), r.id.toString()) }
        return cursors.page(page.items.map(::show), request, page.hasMore, position, total)
    }

    @PostMapping("/api/v1/departments")
    @EolentOperation("identityDepartmentsCreate", idempotent = true)
    @ResponseStatus(HttpStatus.CREATED)
    public fun create(
        @RequestBody body: CreateDepartmentBody,
        response: HttpServletResponse,
    ): DepartmentResponse {
        val department = service.create(body.name)
        response.setHeader("Location", "/api/v1/departments/${department.id}")
        return shown(department, response)
    }

    @GetMapping("/api/v1/departments/{departmentId}")
    @EolentOperation("identityDepartmentsGet")
    public fun get(
        @PathVariable departmentId: String,
        response: HttpServletResponse,
    ): DepartmentResponse = shown(queries.get(id(departmentId)), response)

    @PatchMapping("/api/v1/departments/{departmentId}", consumes = ["application/merge-patch+json", "application/json"])
    @EolentOperation("identityDepartmentsUpdate", ifMatch = true)
    public fun update(
        @PathVariable departmentId: String,
        @SwaggerRequestBody(content = [Content(schema = Schema(implementation = UpdateDepartmentBody::class))])
        @RequestBody patch: Map<String, Any?>,
        request: HttpServletRequest,
        response: HttpServletResponse,
    ): DepartmentResponse {
        // JSON Merge Patch: an absent property is left alone, null clears a name (the empty text, which fails) and a value
        // of the wrong type is invalid at its pointer. The precondition comes first: a stale If-Match is 412.
        val invalidPointers =
            listOfNotNull(
                "/name".takeIf { patch["name"] != null && patch["name"] !is String },
                "/isActive".takeIf { patch["isActive"] != null && patch["isActive"] !is Boolean },
            )
        val change =
            UpdateDepartment(
                name = if ("name" !in patch) null else patch["name"] as? String ?: "",
                isActive = patch["isActive"] as? Boolean,
            )
        val updated =
            service.update(id(departmentId), change) {
                Versions.requireIfMatch(request, it.version)
                if (invalidPointers.isNotEmpty()) {
                    throw ValidationException(
                        invalidPointers.map { ValidationItem(PlatformErrors.Items.INVALID, ProblemLocation.Pointer(it)) },
                    )
                }
            }
        return shown(updated, response)
    }

    @GetMapping("/api/v1/departments/{departmentId}/members")
    @EolentOperation("identityDepartmentsMembersList")
    public fun members(
        @PathVariable departmentId: String,
    ): DepartmentMemberListResponse =
        DepartmentMemberListResponse(
            queries.members(id(departmentId)).map { DepartmentMemberResponse(it.id, it.email, it.displayName) },
        )

    @PutMapping("/api/v1/departments/{departmentId}/members/{userId}")
    @EolentOperation("identityDepartmentsMembersAdd")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun addMember(
        @PathVariable departmentId: String,
        @PathVariable userId: String,
    ) {
        service.addMember(id(departmentId), id(userId))
    }

    @DeleteMapping("/api/v1/departments/{departmentId}/members/{userId}")
    @EolentOperation("identityDepartmentsMembersRemove")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public fun removeMember(
        @PathVariable departmentId: String,
        @PathVariable userId: String,
    ) {
        service.removeMember(id(departmentId), id(userId))
    }

    /** The active departments of the caller (an agent: of the user it acts for). */
    @GetMapping("/api/v1/me/departments")
    @EolentOperation("identityMeDepartmentsList", authenticated = true)
    public fun mine(response: HttpServletResponse): MyDepartmentListResponse {
        val caller = checkNotNull(TenantContext.currentCaller)
        response.setHeader("Cache-Control", "private, no-store")
        val departments = queries.activeDepartmentsOf(caller.onBehalfOf ?: caller.id)
        return MyDepartmentListResponse(departments.map { MyDepartmentResponse(it.id, it.name) })
    }

    private fun shown(
        department: Department,
        response: HttpServletResponse,
    ): DepartmentResponse {
        Versions.setETag(response, department.version)
        return show(department)
    }
}

private fun show(department: Department): DepartmentResponse =
    DepartmentResponse(
        department.id,
        department.name,
        department.isActive,
        department.version,
        department.createdAt,
        department.updatedAt,
    )

// An id that is not a UUID names nothing: the same 404.
private fun id(text: String): UUID =
    runCatching { UUID.fromString(text) }.getOrNull()?.takeIf { it.toString() == text.lowercase() } ?: throw NotFoundException()

private fun position(values: List<String>): DepartmentPosition =
    values
        .takeIf { it.size == 2 }
        ?.let { (createdAt, id) -> runCatching { DepartmentPosition(Instant.parse(createdAt), UUID.fromString(id)) }.getOrNull() }
        ?: throw invalid("cursor")

private fun invalid(parameter: String) = ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter(parameter))
