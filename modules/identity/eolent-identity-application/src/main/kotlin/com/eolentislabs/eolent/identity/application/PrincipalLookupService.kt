package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.identity.contracts.PrincipalLookup
import com.eolentislabs.eolent.identity.contracts.PrincipalSearchPage
import com.eolentislabs.eolent.identity.contracts.PrincipalSummary
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** The [PrincipalLookup] over the module's stores, for the tenant of the scope it is called in. */
public class PrincipalLookupService(
    private val stores: IdentityStores,
) : PrincipalLookup {
    override fun get(id: UUID): PrincipalSummary? = stores.principals.get(id)?.let { PrincipalSummary(it.id, masked(it.displayName)) }

    override fun getMany(ids: Collection<UUID>): List<PrincipalSummary> =
        ids
            .toSet()
            .chunked(PrincipalDirectory.MAX_ITEMS)
            .flatMap { stores.principals.byIds(it, activeUsersOnly = false) }
            .sortedBy { it.id.toString() }
            .map { PrincipalSummary(it.id, masked(it.displayName)) }

    override fun search(
        query: String?,
        cursor: String?,
        limit: Int,
    ): PrincipalSearchPage {
        require(limit in 1..PrincipalDirectory.MAX_ITEMS) { "The limit is 1 to ${PrincipalDirectory.MAX_ITEMS}." }
        val after = cursor?.let { decode(it, query) }
        val page = stores.principals.people(query, limit, after)
        val last = page.items.lastOrNull()
        val next = if (page.hasMore && last != null) encode(PersonPosition(last.displayName, last.id), query) else null
        return PrincipalSearchPage(page.items.map { PrincipalSummary(it.id, it.displayName) }, next, stores.principals.countPeople(query))
    }

    // A name that contains `@` counts as no name, as in the people lookup: a summary never carries an address.
    private fun masked(name: String?): String? = name?.takeUnless { it.contains('@') }

    // A cursor is "<hash of the query>\0N<name>\0<id>" or "<hash>\0U\0<id>" (an unnamed person), in base 64 for a URL.
    private fun encode(
        position: PersonPosition,
        query: String?,
    ): String {
        val body = if (position.displayName == null) "U\u0000${position.id}" else "N${position.displayName}\u0000${position.id}"
        return Base64.getUrlEncoder().withoutPadding().encodeToString("${queryHash(query)}\u0000$body".toByteArray(Charsets.UTF_8))
    }

    // Only what encode wrote is accepted: the text must come back as the same cursor, for the same query.
    private fun decode(
        cursor: String,
        query: String?,
    ): PersonPosition {
        val position =
            runCatching { String(Base64.getUrlDecoder().decode(cursor), Charsets.UTF_8) }.getOrNull()?.let { parse(it, query) }
        return if (position != null && encode(position, query) == cursor) {
            position
        } else {
            throw ValidationException.of(PlatformErrors.Items.INVALID, ProblemLocation.Parameter("cursor"))
        }
    }

    private fun parse(
        text: String,
        query: String?,
    ): PersonPosition? {
        val first = text.indexOf('\u0000')
        val split = text.lastIndexOf('\u0000')
        val id = runCatching { UUID.fromString(text.substring(split + 1)) }.getOrNull()
        val head = if (first in 0 until split) text.substring(first + 1, split) else null
        return when {
            id == null || head == null || text.substring(0, first) != queryHash(query) -> null
            head == "U" -> PersonPosition(null, id)
            head.length > 1 && head.startsWith("N") -> PersonPosition(head.substring(1), id)
            else -> null
        }
    }

    private fun queryHash(query: String?): String =
        MessageDigest.getInstance("SHA-256").digest(query.orEmpty().toByteArray(Charsets.UTF_8)).take(HASH_BYTES).joinToString("") {
            "%02x".format(it)
        }

    private companion object {
        const val HASH_BYTES = 8
    }
}
