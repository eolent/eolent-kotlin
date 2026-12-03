package com.eolentislabs.eolent.kernel.access

import com.eolentislabs.eolent.kernel.errors.PermissionNotHeldException
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Hub spec/permissions.md sections 1 to 3 and ADR 0011, as far as they need no storage or HTTP. */
class AccessTest {
    private fun p(name: String) = PermissionName(name)

    private val users = p("Identity.Users")
    private val create = p("Identity.Users.Create")
    private val delete = p("Identity.Users.Delete")
    private val invoices = p("Invoicing.Invoices.Read")
    private val switch = p("Tenants.Tenants.Switch")
    private val hostCreate = p("Tenants.Tenants.Create")

    private val catalog =
        PermissionCatalog(
            listOf(
                PermissionDefinition(users),
                PermissionDefinition(create, parent = users),
                PermissionDefinition(delete, parent = users),
                PermissionDefinition(invoices),
                PermissionDefinition(switch, PermissionScope.HOST),
                PermissionDefinition(hostCreate, PermissionScope.HOST),
            ),
        )

    private val tenant = UUID.randomUUID()
    private val alice = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val admin = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val bot = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = alice.id)
    private val botForAdmin = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = admin.id)
    private val operator = Caller(PrincipalKind.HOST, UUID.randomUUID())
    private val root = Caller(PrincipalKind.HOST, UUID.randomUUID())

    private val grants =
        object : RoleGrants {
            val tenantGrants =
                mutableMapOf(
                    alice.id to setOf(users, invoices, p("Gone.Module.Permission"), switch),
                    bot.id to setOf(users, create),
                    botForAdmin.id to setOf(delete),
                )

            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ) = if (tenantId == tenant) tenantGrants[principalId].orEmpty() else emptySet()

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = tenantId == tenant && userId == admin.id

            override fun hostGrants(principalId: UUID) = if (principalId == operator.id) setOf(switch, users) else emptySet()

            override fun isHostAdministrator(principalId: UUID) = principalId == root.id
        }
    private val access = AccessEvaluator(catalog, grants)

    @Test
    fun `names are dotted PascalCase with the module first`() {
        assertEquals("Identity", create.module)
        for (bad in listOf("Identity", "identity.Users", "Identity..Users", "Identity.users")) {
            assertFailsWith<IllegalArgumentException>(bad) { PermissionName(bad) }
        }
    }

    @Test
    fun `the hierarchy has no cycles, parents exist and are of the same module`() {
        val a = p("M.A")
        val b = p("M.B")
        assertFailsWith<IllegalArgumentException> {
            PermissionCatalog(listOf(PermissionDefinition(a, parent = b), PermissionDefinition(b, parent = a)))
        }
        assertFailsWith<IllegalArgumentException> { PermissionCatalog(listOf(PermissionDefinition(a, parent = b))) }
        assertFailsWith<IllegalArgumentException> {
            PermissionCatalog(listOf(PermissionDefinition(p("N.X")), PermissionDefinition(a, parent = p("N.X"))))
        }
        assertFailsWith<IllegalArgumentException> { PermissionCatalog(listOf(PermissionDefinition(a), PermissionDefinition(a))) }
    }

    @Test
    fun `exact match - a parent does not pass for a child, nor a child for the parent`() {
        assertTrue(access.holds(alice, tenant, users))
        assertFalse(access.holds(alice, tenant, create))
        assertTrue(access.holds(bot, tenant, users))
        assertFalse(access.holds(Caller(PrincipalKind.USER, UUID.randomUUID(), tenant), tenant, users))
    }

    @Test
    fun `checking an undeclared permission is an error, and stale grants count for nothing`() {
        assertFailsWith<IllegalArgumentException> { access.holds(alice, tenant, p("Gone.Module.Permission")) }
        assertEquals(sortedSetOf(users, invoices), access.effectivePermissions(alice, tenant))
    }

    @Test
    fun `a tenant principal never holds a host permission, even if a grant names one`() {
        assertFalse(access.holds(alice, tenant, switch))
        assertFalse(access.holds(admin, tenant, switch))
    }

    @Test
    fun `the tenant administrator holds every tenant permission, computed now`() {
        assertEquals(catalog.tenantPermissions, access.effectivePermissions(admin, tenant))
        val upgraded = PermissionCatalog(catalog.all + PermissionDefinition(p("Invoicing.Invoices.Post")))
        assertTrue(AccessEvaluator(upgraded, grants).holds(admin, tenant, p("Invoicing.Invoices.Post")))
        assertFalse(AccessEvaluator(upgraded, grants).holds(alice, tenant, p("Invoicing.Invoices.Post")))
    }

    @Test
    fun `an agent holds the intersection of its own grants and its user's permissions, and is never an administrator`() {
        assertEquals(sortedSetOf(users), access.effectivePermissions(bot, tenant))
        assertEquals(sortedSetOf(delete), access.effectivePermissions(botForAdmin, tenant))
    }

    @Test
    fun `a host principal holds its host grants, a host administrator every host permission, in or out of a tenant`() {
        assertEquals(sortedSetOf(switch), access.effectivePermissions(operator, null))
        assertEquals(sortedSetOf(switch), access.effectivePermissions(operator, tenant))
        assertEquals(catalog.hostPermissions, access.effectivePermissions(root, null))
    }

    @Test
    fun `with the option, a host role's tenant permissions count only within a tenant, and tenant grants never`() {
        val lenient = AccessEvaluator(catalog, grants, hostTenantPermissions = true)
        assertEquals(sortedSetOf(switch), lenient.effectivePermissions(operator, null))
        assertEquals(sortedSetOf(switch, users), lenient.effectivePermissions(operator, tenant))
        assertFalse(lenient.holds(operator, tenant, invoices))
        // The host administrator holds every host permission, not every tenant one.
        assertEquals(catalog.hostPermissions, lenient.effectivePermissions(root, tenant))
    }

    @Test
    fun `a user or agent holds permissions only in its own tenant`() {
        assertFailsWith<IllegalArgumentException> { access.effectivePermissions(alice, UUID.randomUUID()) }
        assertFailsWith<IllegalArgumentException> { access.effectivePermissions(alice, null) }
    }

    @Test
    fun `demand refuses with Forbidden and does not name the permission`() {
        access.demand(alice, tenant, users)
        val e = assertFailsWith<PlatformException> { access.demand(alice, tenant, delete) }
        assertEquals(PlatformErrors.FORBIDDEN, e.type)
        assertEquals(null, e.detail)
    }

    @Test
    fun `granting a group expands it to every permission below it of the role's scope`() {
        assertEquals(sortedSetOf(users, create, delete), catalog.expandGroup(users, PermissionScope.TENANT))
        val mixed =
            PermissionCatalog(
                listOf(PermissionDefinition(p("T.All")), PermissionDefinition(p("T.All.Op"), PermissionScope.HOST, p("T.All"))),
            )
        assertEquals(sortedSetOf(p("T.All")), mixed.expandGroup(p("T.All"), PermissionScope.TENANT))
    }

    @Test
    fun `a grantor gives only what they hold, all or nothing, one item per missing permission`() {
        val held = access.effectivePermissions(alice, tenant)
        GrantRule.requireHeld(held, listOf(GivenPermission(users), GivenPermission(invoices)))
        val e =
            assertFailsWith<PermissionNotHeldException> {
                GrantRule.requireHeld(
                    held,
                    listOf(
                        GivenPermission(users, ProblemLocation.Pointer("/permissions/0")),
                        GivenPermission(create, ProblemLocation.Pointer("/permissions/1")),
                        GivenPermission(delete, ProblemLocation.Pointer("/permissions/2")),
                    ),
                )
            }
        assertEquals(403, e.type.status)
        assertEquals(listOf("Identity.Users.Create", "Identity.Users.Delete"), e.items.map { it.detail })
        assertEquals(ProblemLocation.Pointer("/permissions/1"), e.items.first().location)
    }

    @Test
    fun `assigning the administrator role needs every tenant permission`() {
        val everyTenantPermission = catalog.tenantPermissions.map { GivenPermission(it) }
        GrantRule.requireHeld(access.effectivePermissions(admin, tenant), everyTenantPermission)
        assertFailsWith<PermissionNotHeldException> {
            GrantRule.requireHeld(
                access.effectivePermissions(alice, tenant),
                everyTenantPermission,
            )
        }
    }

    @Test
    fun `a tenant role refuses host and undeclared permissions as unknown values`() {
        GrantRule.requireTenantPermissions(catalog, listOf(GivenPermission(users)))
        val e =
            assertFailsWith<ValidationException> {
                GrantRule.requireTenantPermissions(catalog, listOf(GivenPermission(switch), GivenPermission(p("Nope.Never"))))
            }
        assertEquals(2, e.items.size)
        assertTrue(e.items.all { it.code == PlatformErrors.Items.UNKNOWN_VALUE })
    }

    @Test
    fun `PermissionNotHeld has its own exception`() {
        assertFailsWith<IllegalArgumentException> { PlatformException(PlatformErrors.PERMISSION_NOT_HELD) }
        assertFailsWith<IllegalArgumentException> { PermissionNotHeldException(emptyList()) }
    }
}
