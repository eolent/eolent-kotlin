package com.eolentislabs.eolent.web.api

import com.eolentislabs.eolent.kernel.access.AccessEvaluator
import com.eolentislabs.eolent.kernel.access.PermissionCatalog
import com.eolentislabs.eolent.kernel.access.PermissionDefinition
import com.eolentislabs.eolent.kernel.access.PermissionName
import com.eolentislabs.eolent.kernel.access.RoleGrants
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SoftDeleteEndpointsTest {
    private val restore = PermissionName("Notes.Notes.Restore")
    private val purge = PermissionName("Notes.Notes.Purge")
    private val tenant = UUID.randomUUID()
    private val restorer = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val purger = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val plain = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)

    private val grants =
        object : RoleGrants {
            override fun tenantGrants(
                tenantId: UUID,
                principalId: UUID,
            ) = when (principalId) {
                restorer.id -> setOf(restore)
                purger.id -> setOf(purge)
                else -> emptySet()
            }

            override fun isTenantAdministrator(
                tenantId: UUID,
                userId: UUID,
            ) = false

            override fun hostGrants(principalId: UUID) = emptySet<PermissionName>()

            override fun isHostAdministrator(principalId: UUID) = false
        }
    private val endpoints =
        SoftDeleteEndpoints(AccessEvaluator(PermissionCatalog(listOf(PermissionDefinition(restore), PermissionDefinition(purge))), grants))

    private fun asked(vararg values: Any) =
        ListRequest(
            sort = listOf(ListSort("createdAt", false)),
            equal =
                if (values.isEmpty()) {
                    emptyMap()
                } else {
                    mapOf("deleted" to values.toList())
                },
        )

    private fun requests(
        caller: Caller?,
        request: ListRequest,
    ) = TenantContext.run(tenant, caller) { endpoints.requestsDeleted(request, restore.value, purge.value) }

    @Test
    fun `no filter or false is the plain list for anybody`() {
        assertFalse(requests(plain, asked()))
        assertFalse(requests(plain, asked(false)))
    }

    @Test
    fun `deleted true needs Restore or Purge`() {
        assertTrue(requests(restorer, asked(true)))
        assertTrue(requests(purger, asked(true)))
        for (caller in listOf(plain, null)) {
            assertEquals(403, assertFailsWith<PlatformException> { requests(caller, asked(true)) }.type.status)
        }
        assertEquals(PlatformErrors.FORBIDDEN, assertFailsWith<PlatformException> { requests(plain, asked(true)) }.type)
    }

    @Test
    fun `more than one value is refused`() {
        assertFailsWith<ValidationException> { requests(restorer, asked(true, false)) }
    }
}
