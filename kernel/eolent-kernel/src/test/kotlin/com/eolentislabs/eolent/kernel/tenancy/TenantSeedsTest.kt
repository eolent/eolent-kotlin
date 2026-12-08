package com.eolentislabs.eolent.kernel.tenancy

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals

class TenantSeedsTest {
    private val ran = mutableListOf<Pair<String, UUID?>>()

    private fun seed(name: String) =
        object : TenantSeed {
            override fun ensure() {
                ran += name to TenantContext.currentTenantId
            }
        }

    private val a = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
    private val b = UUID.fromString("c2d4e6f8-1a3b-4c5d-9e7f-0a1b2c3d4e5f")
    private val active =
        object : ActiveTenants {
            override fun activeTenantIds(): List<UUID> = listOf(a, b)
        }

    @Test
    fun `every seed runs in the tenant, in order`() {
        TenantSeeds(listOf(seed("first"), seed("second"))).ensure(a)
        assertEquals(listOf("first" to a, "second" to a), ran)
    }

    @Test
    fun `at the start, the seeds run in every active tenant, or only in the fixed one of a single-tenant deployment`() {
        val seeds = TenantSeeds(listOf(seed("lookup")))
        seeds.ensureAll(null, active)
        assertEquals(listOf("lookup" to a, "lookup" to b), ran)
        ran.clear()
        seeds.ensureAll(b, active)
        assertEquals(listOf("lookup" to b), ran)
        ran.clear()
        seeds.ensureAll(null, null)
        assertEquals(emptyList(), ran)
    }

    @Test
    fun `a tenant whose seed fails does not stop the others, and is answered`() {
        val failing =
            object : TenantSeed {
                override fun ensure() {
                    if (TenantContext.currentTenantId == a) error("the database is away")
                }
            }
        val failures = TenantSeeds(listOf(failing, seed("lookup"))).ensureAll(null, active)
        assertEquals(setOf(a), failures.keys)
        assertEquals(listOf("lookup" to b), ran)
    }
}
