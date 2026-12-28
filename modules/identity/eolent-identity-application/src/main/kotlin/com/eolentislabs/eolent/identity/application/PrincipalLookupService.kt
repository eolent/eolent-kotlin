package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.identity.contracts.PrincipalLookup
import com.eolentislabs.eolent.identity.contracts.PrincipalSearchPage
import com.eolentislabs.eolent.identity.contracts.PrincipalSummary
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import java.util.Base64
import java.util.UUID

/** The [PrincipalLookup] over the module's stores, for the tenant of the scope it is called in. */
public class PrincipalLookupService(
    private val stores: IdentityStores,
) : PrincipalLookup {
    override fun get(id: UUID): PrincipalSummary? = stores.principals.get(id)?.let { PrincipalSummary(it.id, it.displayName) }

    override fun getMany(ids: Collection<UUID>): List<PrincipalSummary> =
        ids
            .toSet()
            .chunked(PrincipalDirectory.MAX_ITEMS)
            .flatMap { stores.principals.byIds(it, activeUsersOnly = false) }
            .sortedBy { it.id.toString() }
            .map { PrincipalSummary(it.id, it.displayName) }

    override fun search(
        query: String?,
        cursor: String?,
        limit: Int,
    ): PrincipalSearchPage {
        require(limit in 1..PrincipalDirectory.MAX_ITEMS) { "The limit is 1 to ${PrincipalDirectory.MAX_ITEMS}." }
        val after = cursor?.let(::decode)
        val page = stores.principals.people(query, limit, after)
        val last = page.items.lastOrNull()
        val next = if (page.hasMore && last != null) encode(PersonPosition(last.displayName, last.id)) else null
        return PrincipalSearchPage(page.items.map { PrincipalSummary(it.id, it.displayName) }, next, stores.principals.countPeople(query))
    }

    // A position is a name and an id, or an id alone for an unnamed person: "N<name>\0<id>" or "U\0<id>", in base 64 for a URL.
    private fun encode(position: PersonPosition): String {
        val text = if (position.displayName == null) "U\u0000${position.id}" else "N${position.displayName}\u0000${position.id}"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray(Charsets.UTF_8))
    }

    private fun decode(cursor: String): PersonPosition {
        val text = runCatching { String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8) }.getOrNull()
        val split = text?.lastIndexOf('\u0000') ?: -1
        val id = text?.takeIf { split > 0 }?.substring(split + 1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        val head = text?.takeIf { split > 0 }?.substring(0, split)
        val position =
            when {
                id == null || head == null -> null
                head == "U" -> PersonPosition(null, id)
                head.startsWith("N") -> PersonPosition(head.substring(1), id)
                else -> null
            }
        return position ?: throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
    }
}
