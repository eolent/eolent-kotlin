package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The built-in Everyone role (hub ADR 0038, `spec/permissions.md` section 2) as far as it needs no storage: who holds it,
 * what it holds, agents, and a source of grants that is down. The conformance cases of the plan are named in each test.
 */
class EveryoneRoleTest {
    private val people = PermissionName("Identity.People.Read")
    private val users = PermissionName("Identity.Users.Read")
    private val hostOnly = PermissionName("Tenants.Tenants.Create")

    private val catalog =
        PermissionCatalog(
            listOf(
                PermissionDefinition(people, heldByEveryone = true),
                PermissionDefinition(users),
                PermissionDefinition(hostOnly, PermissionScope.HOST),
            ),
        )

    private val tenant = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val active = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val invited = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val disabled = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val withRole = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val agentGranted = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = active.id)
    private val agentNothing = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = active.id)
    private val agentOfInvited = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = invited.id)
    private val operator = Caller(PrincipalKind.HOST, UUID.randomUUID())

    private var sourceDown = false

    private val grants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ): Set<PermissionName> {
                // The external source of a deployment answers for users; an agent's own grants stay with the host.
                if (sourceDown && principalId != agentGranted.id && principalId != agentOfInvited.id) {
                    throw PlatformException(PlatformErrors.UNAVAILABLE)
                }
                return when (principalId) {
                    withRole.id -> setOf(users)
                    agentGranted.id, agentOfInvited.id -> setOf(people)
                    else -> emptySet()
                }
            }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun isActiveUser(
                tenantId: UUID,
                userId: UUID,
            ) = tenantId == tenant && userId in setOf(active.id, withRole.id)

            override fun hostGrants(principalId: UUID): Set<PermissionName> = emptySet()

            override fun isHostAdministrator(principalId: UUID) = false
        }
    private val access = AccessEvaluator(catalog, grants)

    @Test
    fun `case 1 - an active user with no role holds the permission and it is in the effective permissions`() {
        assertTrue(access.holds(active, tenant, people))
        assertEquals(sortedSetOf(people), access.effectivePermissions(active, tenant))
        assertTrue(access.holds(withRole, tenant, people))
        assertEquals(sortedSetOf(people, users), access.effectivePermissions(withRole, tenant))
    }

    @Test
    fun `case 2 - an invited and a disabled user hold nothing of it`() {
        for (user in listOf(invited, disabled)) {
            assertFalse(access.holds(user, tenant, people))
            assertEquals(emptySet(), access.effectivePermissions(user, tenant))
        }
    }

    @Test
    fun `case 4 - a permission without the property is held only through a role`() {
        assertFalse(access.holds(active, tenant, users))
        assertTrue(access.holds(withRole, tenant, users))
    }

    @Test
    fun `case 5 - an agent holds an Everyone permission only when it was explicitly granted it`() {
        assertTrue(access.holds(agentGranted, tenant, people))
        assertEquals(sortedSetOf(people), access.effectivePermissions(agentGranted, tenant))
        assertFalse(access.holds(agentNothing, tenant, people))
        assertEquals(emptySet(), access.effectivePermissions(agentNothing, tenant))
        // The user it acts for must be active: an agent is never more than its user.
        assertFalse(access.holds(agentOfInvited, tenant, people))
        assertEquals(emptySet(), access.effectivePermissions(agentOfInvited, tenant))
    }

    @Test
    fun `a host principal does not hold it, and the role never reaches another tenant`() {
        assertFalse(access.holds(operator, null, people))
        assertFalse(access.holds(operator, tenant, people))
        assertFailsWith<IllegalArgumentException> { access.effectivePermissions(active, other) }
        assertFailsWith<IllegalArgumentException> { access.holds(active, other, people) }
    }

    @Test
    fun `no query for the role when no module declares an Everyone permission`() {
        val none = PermissionCatalog(listOf(PermissionDefinition(users)))
        var asked = 0
        val counting =
            object : RoleGrants by grants {
                override fun isActiveUser(
                    tenantId: UUID,
                    userId: UUID,
                ): Boolean {
                    asked++
                    return true
                }
            }
        AccessEvaluator(none, counting).effectivePermissions(active, tenant)
        assertEquals(0, asked)
    }

    @Test
    fun `case 10 - with the source of grants down an active user still passes an Everyone check, and other checks answer 503`() {
        sourceDown = true
        assertTrue(access.holds(active, tenant, people))
        assertTrue(access.holds(withRole, tenant, people))
        assertTrue(access.holds(agentGranted, tenant, people))
        access.demand(active, tenant, people)
        val failure = assertFailsWith<PlatformException> { access.holds(withRole, tenant, users) }
        assertEquals(PlatformErrors.UNAVAILABLE, failure.type)
        // An invited user is not answered locally: it is not active, so the check goes to the source as before.
        assertFailsWith<PlatformException> { access.holds(invited, tenant, people) }
        assertFailsWith<PlatformException> { access.effectivePermissions(active, tenant) }
    }

    @Test
    fun `case 7 - a permission added by an upgrade reaches existing users without a grant`() {
        val before = AccessEvaluator(PermissionCatalog(listOf(PermissionDefinition(users))), grants)
        assertEquals(emptySet(), before.effectivePermissions(active, tenant))
        assertEquals(sortedSetOf(people), access.effectivePermissions(active, tenant))
    }

    @Test
    fun `case 8 - the set that carries the property is the spec's list`() {
        assertEquals(setOf(people), EveryonePermissions.LIST)
        assertEquals(EveryonePermissions.LIST, catalog.everyonePermissions)
    }
}
