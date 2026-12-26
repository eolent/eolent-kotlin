package com.eolentislabs.eolent.identity.application

import com.eolentislabs.eolent.identity.contracts.PrincipalContact
import com.eolentislabs.eolent.identity.contracts.PrincipalDirectory
import com.eolentislabs.eolent.identity.domain.PrincipalStatus
import com.eolentislabs.eolent.identity.domain.Role
import java.util.UUID

/** The [PrincipalDirectory] over the module's stores, for the tenant of the scope it is called in. */
public class PrincipalDirectoryService(
    private val stores: IdentityStores,
) : PrincipalDirectory {
    override fun roleHolderIds(roleName: String): List<UUID> {
        val role = stores.roles.findByName(Role.normalize(roleName)) ?: return emptyList()
        return stores.assignments.holderIds(role.id, setOf(PrincipalStatus.ACTIVE), PrincipalDirectory.MAX_HOLDERS)
    }

    override fun contacts(ids: Collection<UUID>): List<PrincipalContact> {
        val distinct = ids.toSet()
        require(distinct.size <= PrincipalDirectory.MAX_ITEMS) { "At most ${PrincipalDirectory.MAX_ITEMS} ids at a time." }
        return stores.principals.activeUsers(distinct).map {
            PrincipalContact(it.id, it.email.takeUnless(::isMadeUp), it.displayName)
        }
    }

    // An address that sign-in made up for a person without a verified one ends in `.invalid` (a reserved name) and is never given out.
    private fun isMadeUp(email: String): Boolean = email.endsWith(".invalid", ignoreCase = true)
}
