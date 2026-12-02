package com.eolentislabs.eolent.kernel.tenancy

import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class TenantContextTest {
    private val tenant = UUID.randomUUID()
    private val other = UUID.randomUUID()
    private val user = Caller(PrincipalKind.USER, UUID.randomUUID(), tenantId = tenant)
    private val host = Caller(PrincipalKind.HOST, UUID.randomUUID())

    @Test
    fun `outside any scope there is no tenant and no caller, and requiring a tenant fails closed`() {
        assertNull(TenantContext.currentTenantId)
        assertNull(TenantContext.currentCaller)
        assertFailsWith<TenantRequiredException> { TenantContext.requireTenantId() }
    }

    @Test
    fun `run binds tenant and caller for the block only`() {
        TenantContext.run(tenant, user) {
            assertEquals(tenant, TenantContext.requireTenantId())
            assertEquals(user, TenantContext.currentCaller)
        }
        assertNull(TenantContext.currentTenantId)
    }

    @Test
    fun `a host principal is bound to a tenant by run, and inTenant is for system work only`() {
        TenantContext.run(other, host) {
            assertEquals(other, TenantContext.currentTenantId)
            assertEquals(host, TenantContext.currentCaller)
        }
        TenantContext.run(null, host) {
            assertFailsWith<IllegalStateException> { TenantContext.inTenant(other) { } }
        }
        TenantContext.inTenant(other) {
            assertEquals(other, TenantContext.requireTenantId())
            assertNull(TenantContext.currentCaller)
        }
    }

    @Test
    fun `clearing the tenant or the caller inside a scope that has one is refused, not silently ignored`() {
        TenantContext.run(tenant, user) {
            assertFailsWith<IllegalStateException> { TenantContext.run(null, user) { } }
            assertFailsWith<IllegalStateException> { TenantContext.run(tenant, null) { } }
        }
    }

    @Test
    fun `a user or agent is never bound to another tenant, also not through inTenant`() {
        assertFailsWith<IllegalStateException> { TenantContext.run(other, user) { } }
        // With no tenant (a none operation) a user acts in none, and tenant-scoped data fails closed.
        TenantContext.run(null, user) { assertFailsWith<TenantRequiredException> { TenantContext.requireTenantId() } }
        TenantContext.run(tenant, user) {
            assertFailsWith<IllegalStateException> { TenantContext.inTenant(other) { } }
        }
    }

    @Test
    fun `a block returning null runs once`() {
        var runs = 0
        val result: String? =
            TenantContext.run(null, null) {
                runs++
                null
            }
        assertNull(result)
        assertEquals(1, runs)
    }

    @Test
    fun `the context does not cross into an executor thread`() {
        Executors.newVirtualThreadPerTaskExecutor().use { ex ->
            val seen = TenantContext.run(tenant, user) { ex.submit<UUID?> { TenantContext.currentTenantId }.get() }
            assertNull(seen)
        }
    }

    @Test
    fun `callers are consistent with their kind`() {
        assertFailsWith<IllegalArgumentException> { Caller(PrincipalKind.HOST, UUID.randomUUID(), tenantId = tenant) }
        assertFailsWith<IllegalArgumentException> { Caller(PrincipalKind.USER, UUID.randomUUID()) }
        assertFailsWith<IllegalArgumentException> { Caller(PrincipalKind.USER, UUID.randomUUID(), tenant, onBehalfOf = UUID.randomUUID()) }
        Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = UUID.randomUUID())
        assertFailsWith<IllegalArgumentException> { Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant) }
    }
}
