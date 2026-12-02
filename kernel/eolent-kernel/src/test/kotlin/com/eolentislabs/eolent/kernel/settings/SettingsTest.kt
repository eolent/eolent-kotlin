package com.eolentislabs.eolent.kernel.settings

import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.ProblemLocation
import com.eolentislabs.eolent.kernel.errors.ValidationException
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ManifestValue
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.JsonNodeFactory
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SettingsTest {
    private val modules =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """
                    {
                      "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                      "settings": [
                        { "name": "Shop.Theme", "valueType": "string", "default": "light", "scope": "user" },
                        { "name": "Shop.PageSize", "valueType": "integer", "default": 20, "scope": "tenant" },
                        { "name": "Shop.TaxRate", "valueType": "number", "default": 21 },
                        { "name": "Shop.Open", "valueType": "boolean" }
                      ]
                    }
                    """,
                    "shop",
                ),
            ),
        )
    private var now = Instant.parse("2026-12-02T10:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        }
    private val store = CountingStore()
    private val settings = Settings(modules, store, clock)
    private val tenant = UUID.randomUUID()
    private val user = UUID.randomUUID()
    private val inTenant = SettingContext(tenant)
    private val asUser = SettingContext(tenant, user)

    private class CountingStore : SettingStore {
        val inner = InMemorySettingStore()
        var reads = 0
        var failing = false

        override fun get(key: SettingKey): JsonNode? {
            reads++
            check(!failing) { "the store is down" }
            return inner.get(key)
        }

        override fun set(
            key: SettingKey,
            value: JsonNode,
        ) = inner.set(key, value)

        override fun remove(key: SettingKey) = inner.remove(key)
    }

    @Test
    fun `the most specific level the scope allows wins, then the default`() {
        assertEquals("light", settings.string("Shop.Theme", asUser))
        settings.set("Shop.Theme", SettingLevel.GLOBAL, ManifestValue.Text("blue"))
        settings.set("Shop.Theme", SettingLevel.TENANT, ManifestValue.Text("green"), inTenant)
        assertEquals("green", settings.string("Shop.Theme", asUser))
        settings.set("Shop.Theme", SettingLevel.USER, ManifestValue.Text("dark"), asUser)
        assertEquals("dark", settings.string("Shop.Theme", asUser))
        assertEquals("green", settings.string("Shop.Theme", inTenant))
        assertEquals("blue", settings.string("Shop.Theme", SettingContext.GLOBAL))
        settings.remove("Shop.Theme", SettingLevel.USER, asUser)
        assertEquals("green", settings.string("Shop.Theme", asUser))
    }

    @Test
    fun `each value type reads as its own type, with the type's zero when nothing is declared`() {
        assertEquals(20L, settings.long("Shop.PageSize", inTenant))
        assertEquals(0, BigDecimal(21).compareTo(settings.number("Shop.TaxRate")))
        assertFalse(settings.boolean("Shop.Open"))
        settings.set("Shop.TaxRate", SettingLevel.GLOBAL, ManifestValue.Integer(15))
        assertEquals(ManifestValue.Number(BigDecimal.valueOf(15)), settings.value("Shop.TaxRate"))
        assertFailsWith<IllegalArgumentException> { settings.string("Shop.PageSize") }
        assertFailsWith<IllegalArgumentException> { settings.value("Shop.Unknown") }
        assertTrue(settings.isDeclared("Shop.Open"))
    }

    @Test
    fun `without a context the current tenant and user are used`() {
        settings.set("Shop.Theme", SettingLevel.USER, ManifestValue.Text("dark"), asUser)
        val caller = Caller(PrincipalKind.USER, user, tenant)
        assertEquals("dark", TenantContext.run(tenant, caller) { settings.string("Shop.Theme") })
        // An agent is not the user it acts for: it reads the tenant's value.
        val agent = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = user)
        assertEquals("light", TenantContext.run(tenant, agent) { settings.string("Shop.Theme") })
    }

    @Test
    fun `a value is set only at a level the scope allows, for an owner, with the setting's type`() {
        fun failure(block: () -> Unit) = assertFailsWith<ValidationException> { block() }.items.single()
        val level = failure { settings.set("Shop.PageSize", SettingLevel.USER, ManifestValue.Integer(5), asUser) }
        assertEquals(PlatformErrors.Items.UNKNOWN_VALUE, level.code)
        assertEquals(ProblemLocation.Pointer("/level"), level.location)
        val tenantMissing = failure { settings.set("Shop.PageSize", SettingLevel.TENANT, ManifestValue.Integer(5), SettingContext.GLOBAL) }
        assertEquals(ProblemLocation.Pointer("/tenantId"), tenantMissing.location)
        val userMissing = failure { settings.set("Shop.Theme", SettingLevel.USER, ManifestValue.Text("x"), inTenant) }
        assertEquals(ProblemLocation.Pointer("/userId"), userMissing.location)
        val type = failure { settings.set("Shop.PageSize", SettingLevel.GLOBAL, ManifestValue.Text("5")) }
        assertEquals(PlatformErrors.Items.INVALID, type.code)
        assertFailsWith<IllegalArgumentException> { SettingContext(null, user) }
    }

    @Test
    fun `a stored value of the wrong type is ignored, and the level shows only what is stored there`() {
        store.inner.set(SettingKey("Shop.PageSize", SettingLevel.TENANT, tenant, null), JsonNodeFactory.instance.stringNode("many"))
        assertEquals(20L, settings.long("Shop.PageSize", inTenant))
        assertNull(settings.valueAt("Shop.PageSize", SettingLevel.TENANT, inTenant))
        settings.set("Shop.PageSize", SettingLevel.TENANT, ManifestValue.Integer(50), inTenant)
        assertEquals(ManifestValue.Integer(50), settings.valueAt("Shop.PageSize", SettingLevel.TENANT, inTenant))
        assertNull(settings.valueAt("Shop.PageSize", SettingLevel.GLOBAL, inTenant))
        assertNull(settings.valueAt("Shop.PageSize", SettingLevel.USER, asUser), "the scope has no user level")
    }

    @Test
    fun `reads are cached until they expire, and a write through the service is seen at once`() {
        settings.long("Shop.PageSize", inTenant)
        val reads = store.reads
        settings.long("Shop.PageSize", inTenant)
        assertEquals(reads, store.reads)
        settings.set("Shop.PageSize", SettingLevel.TENANT, ManifestValue.Integer(40), inTenant)
        assertEquals(40L, settings.long("Shop.PageSize", inTenant))
        // A write by another instance is seen once the entry expires.
        store.inner.set(SettingKey("Shop.PageSize", SettingLevel.TENANT, tenant, null), JsonNodeFactory.instance.numberNode(41))
        assertEquals(40L, settings.long("Shop.PageSize", inTenant))
        now += Duration.ofSeconds(31)
        assertEquals(41L, settings.long("Shop.PageSize", inTenant))
    }

    @Test
    fun `after a store failure reads fail at once until the back-off has passed`() {
        store.failing = true
        assertFailsWith<IllegalStateException> { settings.long("Shop.PageSize", inTenant) }
        val reads = store.reads
        assertFailsWith<IllegalStateException> { settings.long("Shop.PageSize", inTenant) }
        assertEquals(reads, store.reads, "the store is not asked during the back-off")
        store.failing = false
        now += Duration.ofSeconds(5)
        assertEquals(20L, settings.long("Shop.PageSize", inTenant))
    }
}
