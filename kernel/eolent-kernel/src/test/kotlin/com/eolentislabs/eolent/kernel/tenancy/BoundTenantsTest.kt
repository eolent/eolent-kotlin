package com.eolentislabs.eolent.kernel.tenancy

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.BoundCreatePermissions
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.manifest.ManifestException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BoundTenantsTest {
    private val bound = UUID.fromString("aaaaaaaa-0000-4000-8000-000000000001")
    private val other = UUID.fromString("bbbbbbbb-0000-4000-8000-000000000002")

    private fun manifest(
        noteCreate: String = "Shop.Notes.Create",
        noteEntity: String = """, "entity": "Note"""",
    ) = ManifestReader.read(
        """
            {
              "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
              "permissions": [{ "name": "Shop.Products" }, { "name": "Shop.Products.Create" }, { "name": "Shop.Notes.Create" }],
              "entities": [{ "name": "Product", "tenancy": "boundTenant" }, { "name": "Note" }],
              "operations": [
                { "operationId": "shopProductsList", "method": "GET", "path": "/api/v1/products", "permission": "Shop.Products", "entity": "Product" },
                { "operationId": "shopProductsCreate", "method": "POST", "path": "/api/v1/products", "permission": "Shop.Products.Create", "entity": "Product" },
                { "operationId": "shopNotesCreate", "method": "POST", "path": "/api/v1/notes", "permission": "$noteCreate"$noteEntity }
              ]
            }
            """,
        "shop",
    )

    private val modules = ModuleSet.of(listOf(manifest()))

    @Test
    fun `the setting names the bound tenant, and a single deployment has its own`() {
        assertEquals(bound, ConfiguredBoundTenants(mapOf("shop" to bound.toString())) { null }.boundTenant("shop"))
        assertEquals(other, ConfiguredBoundTenants(emptyMap()) { other }.boundTenant("shop"))
        BoundTenants.require(modules, ConfiguredBoundTenants(emptyMap()) { other })
    }

    @Test
    fun `an application with no bound tenant does not start, and a wrong value is refused`() {
        val missing = assertFailsWith<IllegalStateException> { BoundTenants.require(modules, ConfiguredBoundTenants(emptyMap()) { null }) }
        assertContains(missing.message!!, "module \"shop\"")
        val wrong = assertFailsWith<IllegalArgumentException> { ConfiguredBoundTenants(mapOf("shop" to "the-shop")) { null } }
        assertContains(wrong.message!!, "eolent.bound-tenants.shop")
    }

    @Test
    fun `the create permission passes no check outside the bound tenant, the administrator's included`() {
        val administrator =
            object : RoleGrants {
                override fun tenantGrants(
                    tenantId: UUID,
                    principalId: UUID,
                ) = emptySet<PermissionName>()

                override fun isTenantAdministrator(
                    tenantId: UUID,
                    userId: UUID,
                ) = true

                override fun hostGrants(principalId: UUID) = emptySet<PermissionName>()

                override fun isHostAdministrator(principalId: UUID) = false
            }
        val access = AccessEvaluator(modules.permissions, administrator, boundCreates = BoundCreatePermissions(modules) { bound })
        val create = PermissionName("Shop.Products.Create")
        for ((tenant, passes) in listOf(bound to true, other to false)) {
            val caller = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
            assertTrue(access.holds(caller, tenant, PermissionName("Shop.Products")))
            assertEquals(passes, access.holds(caller, tenant, create))
            assertEquals(passes, create in access.usablePermissions(caller, tenant))
            // The grants are unchanged: only the check refuses.
            assertTrue(create in access.effectivePermissions(caller, tenant))
        }
        assertFalse(access.usablePermissions(Caller(PrincipalKind.USER, UUID.randomUUID(), other), other).contains(create))
    }

    @Test
    fun `a permission that creates boundTenant rows is not shared with an operation of another entity or of none`() {
        val refused = assertFailsWith<ManifestException> { manifest(noteCreate = "Shop.Products.Create") }
        assertContains(refused.problems.single(), "operation shopNotesCreate of entity Note has the permission")
        val none = assertFailsWith<ManifestException> { manifest("Shop.Products.Create", noteEntity = "") }
        assertContains(none.problems.single(), "operation shopNotesCreate has the permission")
        manifest(noteEntity = "")
    }
}
