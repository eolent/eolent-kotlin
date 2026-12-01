package com.eolentislabs.eolent.kernel.tenancy

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hub spec/tenancy.md, the cases of section 6 that do not need a database or HTTP. */
class TenantResolverTest {
    private val a = TenantInfo(UUID.fromString("0190a000-0000-7000-8000-00000000000a"), "alpha", TenantStatus.ACTIVE)
    private val b = TenantInfo(UUID.fromString("0190b000-0000-7000-8000-00000000000b"), "beta", TenantStatus.ACTIVE)
    private val s = TenantInfo(UUID.fromString("0190c000-0000-7000-8000-00000000000c"), "sleepy", TenantStatus.SUSPENDED)
    private val unknown = UUID.fromString("0190d000-0000-7000-8000-00000000000d")

    private var lookups = 0
    private val directory =
        object : TenantDirectory {
            private val all = listOf(a, b, s)

            override fun findById(id: UUID) = all.firstOrNull { it.id == id }.also { lookups++ }

            override fun findBySlug(slug: String) = all.firstOrNull { it.slug == slug }.also { lookups++ }
        }
    private val options = TenancyOptions(baseDomain = "example.test", reservedLabels = setOf("api", "WWW"))

    private fun resolve(
        signals: TenantSignals,
        operation: Tenancy = Tenancy.TENANT_SCOPED,
        opts: TenancyOptions = options,
        canSwitch: Boolean = false,
    ) = TenantResolver.resolve(signals, operation, directory, opts, canSwitchTenants = { canSwitch })

    private fun tenantUser(tenant: UUID) = TenantSignals(authenticated = true, tokenTenantId = tenant)

    private val host = TenantSignals(authenticated = true)
    private val anonymous = TenantSignals(authenticated = false)

    @Test
    fun `a tenant principal acts in the tenant of its token`() {
        assertEquals(a, resolve(tenantUser(a.id)).tenant)
    }

    @Test
    fun `a token with tenant A and a header naming B is a mismatch, whether or not B exists`() {
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(header = b.id.toString())).error)
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(header = unknown.toString())).error)
    }

    @Test
    fun `a tenant principal's host label naming another or no tenant is a mismatch`() {
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(hostName = "beta.example.test")).error)
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(hostName = "nobody.example.test")).error)
        assertEquals(a, resolve(tenantUser(a.id).copy(hostName = "ALPHA.example.test")).tenant)
    }

    @Test
    fun `a token naming a tenant that does not exist is unauthenticated`() {
        assertEquals(TenantError.UNAUTHENTICATED, resolve(tenantUser(unknown)).error)
    }

    @Test
    fun `an unauthenticated request resolves from the header or the host name, and an unknown tenant is not found`() {
        assertEquals(a, resolve(anonymous.copy(header = a.id.toString())).tenant)
        assertEquals(b, resolve(anonymous.copy(hostName = "beta.example.test")).tenant)
        assertEquals(TenantError.NOT_FOUND, resolve(anonymous.copy(header = unknown.toString())).error)
        assertEquals(TenantError.NOT_FOUND, resolve(anonymous.copy(hostName = "nobody.example.test")).error)
    }

    @Test
    fun `header and host name naming different tenants is a mismatch`() {
        assertEquals(TenantError.MISMATCH, resolve(anonymous.copy(header = a.id.toString(), hostName = "beta.example.test")).error)
    }

    @Test
    fun `a tenant-scoped operation with no tenant signal needs a tenant, a none operation does not`() {
        assertEquals(TenantError.REQUIRED, resolve(anonymous).error)
        assertEquals(TenantError.REQUIRED, resolve(host).error)
        val none = resolve(anonymous, Tenancy.NONE)
        assertTrue(none.succeeded)
        assertNull(none.tenant)
    }

    @Test
    fun `a host principal without the switching permission is forbidden before any lookup, even for a tenant that does not exist`() {
        lookups = 0
        assertEquals(TenantError.FORBIDDEN, resolve(host.copy(header = unknown.toString())).error)
        assertEquals(TenantError.FORBIDDEN, resolve(host.copy(hostName = "nobody.example.test")).error)
        assertEquals(0, lookups)
    }

    @Test
    fun `a host principal with the permission acts within the named tenant, also a suspended one`() {
        assertEquals(b, resolve(host.copy(header = b.id.toString()), canSwitch = true).tenant)
        assertEquals(s, resolve(host.copy(header = s.id.toString()), canSwitch = true).tenant)
        assertEquals(TenantError.NOT_FOUND, resolve(host.copy(header = unknown.toString()), canSwitch = true).error)
    }

    @Test
    fun `a header that is not a canonical UUID is a validation error on the header, checked first`() {
        lookups = 0
        for (raw in listOf("alpha", "1-2-3-4-5", "{${a.id}}", a.id.toString().replace("-", ""), "")) {
            assertEquals(TenantError.INVALID_HEADER, resolve(host.copy(header = raw)).error, raw)
        }
        assertEquals(TenantResolver.HEADER_NAME, TenantError.INVALID_HEADER.parameter)
        assertEquals(0, lookups)
        assertEquals(a, resolve(anonymous.copy(header = a.id.toString().uppercase())).tenant)
    }

    @Test
    fun `a suspended tenant blocks tenant-scoped operations for its users and anonymous callers, not none operations`() {
        assertEquals(TenantError.SUSPENDED, resolve(tenantUser(s.id)).error)
        assertEquals(TenantError.SUSPENDED, resolve(anonymous.copy(header = s.id.toString())).error)
        assertTrue(resolve(tenantUser(s.id), Tenancy.NONE).succeeded)
    }

    @Test
    fun `a none operation still applies resolution errors but establishes no tenant`() {
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(header = b.id.toString()), Tenancy.NONE).error)
        assertEquals(TenantError.NOT_FOUND, resolve(anonymous.copy(header = unknown.toString()), Tenancy.NONE).error)
        assertNull(resolve(anonymous.copy(header = a.id.toString()), Tenancy.NONE).tenant)
    }

    @Test
    fun `a fixed tenant serves anonymous callers and host principals with the permission, and is never compared`() {
        val fixed = options.copy(fixedTenantId = a.id)
        assertEquals(a, resolve(anonymous, opts = fixed).tenant)
        assertEquals(a, resolve(host, opts = fixed, canSwitch = true).tenant)
        assertEquals(TenantError.FORBIDDEN, resolve(host, opts = fixed).error)
        assertEquals(b, resolve(anonymous.copy(header = b.id.toString()), opts = fixed).tenant)
        assertEquals(TenantError.MISMATCH, resolve(tenantUser(a.id).copy(header = b.id.toString()), opts = fixed).error)
    }

    @Test
    fun `host labels need the base domain, one label, and no reserved label`() {
        assertEquals("alpha", TenantResolver.hostLabel("Alpha.Example.Test", options))
        assertEquals("alpha", TenantResolver.hostLabel("alpha.example.test.", options))
        assertNull(TenantResolver.hostLabel("api.example.test", options))
        assertNull(TenantResolver.hostLabel("www.example.test", options))
        assertNull(TenantResolver.hostLabel("a.b.example.test", options))
        assertNull(TenantResolver.hostLabel("example.test", options))
        assertNull(TenantResolver.hostLabel("alpha.other.test", options))
        assertNull(TenantResolver.hostLabel("alpha.example.test", TenancyOptions()))
        kotlin.test.assertFailsWith<IllegalArgumentException> { TenantSignals(authenticated = false, tokenTenantId = a.id) }
        assertFalse(host.isTenantPrincipal)
    }
}
