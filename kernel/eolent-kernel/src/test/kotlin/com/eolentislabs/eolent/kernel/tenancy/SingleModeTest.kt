package com.eolentislabs.eolent.kernel.tenancy

import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Hub `spec/tenancy.md` section 2a: the `single` deployment mode. */
class SingleModeTest {
    private val builtIn = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
    private val options = TenancyOptions(mode = TenancyMode.SINGLE, builtInTenantId = builtIn, builtInTenantName = "Acme")
    private val nothing =
        object : TenantDirectory {
            override fun findById(id: UUID): TenantInfo? = error("a single deployment looks no tenant up")

            override fun findBySlug(slug: String): TenantInfo? = error("a single deployment looks no tenant up")
        }

    private fun resolve(
        signals: TenantSignals,
        operation: Tenancy = Tenancy.TENANT_SCOPED,
    ) = TenantResolver.resolve(signals, operation, nothing, options) { error("nobody switches tenants in a single deployment") }

    @Test
    fun `every request runs in the built-in tenant, whatever the header and the host say`() {
        for (signals in listOf(
            TenantSignals(authenticated = false),
            TenantSignals(authenticated = true, tokenTenantId = builtIn),
            TenantSignals(authenticated = false, header = "not a uuid", hostName = "alpha.example.test"),
            TenantSignals(authenticated = true, tokenTenantId = builtIn, header = UUID.randomUUID().toString()),
        )) {
            val resolution = resolve(signals)
            assertNull(resolution.error)
            assertEquals(TenantInfo(builtIn, "default", TenantStatus.ACTIVE, "Acme"), resolution.tenant)
        }
    }

    @Test
    fun `an operation without tenancy gets no tenant and no error`() {
        val resolution = resolve(TenantSignals(authenticated = false, header = "x"), Tenancy.NONE)
        assertTrue(resolution.succeeded)
        assertNull(resolution.tenant)
    }

    @Test
    fun `the directory knows the built-in tenant only`() {
        val directory = BuiltInTenantDirectory(options)
        assertEquals("Acme", directory.findById(builtIn)?.name)
        assertEquals(builtIn, directory.findBySlug("default")?.id)
        assertNull(directory.findById(UUID.randomUUID()))
        assertNull(directory.findBySlug("alpha"))
    }

    @Test
    fun `settings that do not fit together are refused`() {
        val cases: List<Pair<String, () -> TenancyOptions>> =
            listOf(
                "built-in-tenant-id" to { TenancyOptions(mode = TenancyMode.SINGLE) },
                "built-in-tenant-id" to { TenancyOptions(mode = TenancyMode.SINGLE, builtInTenantId = UUID(0, 0)) },
                "base-domain" to { options.copy(baseDomain = "example.test") },
                "reserved-labels" to { options.copy(reservedLabels = setOf("api")) },
                "fixed-tenant-id" to { options.copy(fixedTenantId = builtIn) },
                "built-in-tenant-id" to { TenancyOptions(builtInTenantId = builtIn) },
                "built-in-tenant-name" to { TenancyOptions(builtInTenantName = "Acme") },
            )
        for ((key, build) in cases) {
            val refusal = assertFailsWith<IllegalArgumentException> { build() }
            assertTrue(key in refusal.message.orEmpty(), refusal.message)
        }
    }

    @Test
    fun `code without a request runs in the built-in tenant`() {
        assertEquals(builtIn, options.onlyTenantId)
        assertNull(TenancyOptions().onlyTenantId)
        assertNull(TenancyOptions().builtInTenant)
    }
}
