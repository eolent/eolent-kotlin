package com.eolentislabs.eolent.identity.api

import com.eolentislabs.eolent.identity.application.PersonPosition
import com.eolentislabs.eolent.identity.application.UserQueries
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.web.api.EolentList
import com.eolentislabs.eolent.web.api.ListCursors
import com.eolentislabs.eolent.web.api.ListPage
import com.eolentislabs.eolent.web.api.ListRequest
import com.eolentislabs.eolent.web.api.page
import com.eolentislabs.eolent.web.security.EolentOperation
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** A person as the picker shows it: the id and the display name, nothing else (no address, status or role). */
public data class PersonResponse(
    val id: UUID,
    /** Null for a user with no name, and for a name that contains `@`: it counts as no name. */
    val displayName: String?,
)

/**
 * The names-only lookup of the active people of the current tenant, for picking a colleague (hub `spec/permissions.md`
 * section 2, "Picking a person"; plan `people-picker`). It writes no name into a log, an event or an audit entry.
 */
@RestController
public class PeopleController(
    private val queries: UserQueries,
    private val cursors: ListCursors,
) {
    @GetMapping("/api/v1/user-lookup")
    @EolentOperation("identityPeopleList")
    @EolentList(sortable = ["displayName"], defaultSort = "displayName", searchable = true)
    public fun list(request: ListRequest): ListPage<PersonResponse> {
        // Ascending only: a descending sort is not offered.
        if (request.sort.single().descending) {
            throw ValidationException.of(PlatformErrors.Items.UNKNOWN_VALUE, ProblemLocation.Parameter("sort"))
        }
        val after = request.after.takeIf { it.isNotEmpty() }?.let(::position)
        val total = if (request.includeTotal) queries.countPeople(request.search).toLong() else null
        val page = queries.people(request.search, request.limit, after)
        val people = page.items.map { PersonResponse(it.id, it.displayName) }
        // A named person's position is its name and id, an unnamed one's its id alone.
        val at = { p: PersonResponse -> listOfNotNull(p.displayName, p.id.toString()) }
        return cursors.page(people, request, page.hasMore, at, total)
    }
}

private fun position(values: List<String>): PersonPosition {
    val id = values.lastOrNull()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
    if (id == null || values.size !in 1..2) {
        throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
    }
    return PersonPosition(values.firstOrNull()?.takeIf { values.size == 2 }, id)
}
