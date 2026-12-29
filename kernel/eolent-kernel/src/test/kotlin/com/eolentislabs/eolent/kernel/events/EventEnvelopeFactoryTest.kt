package com.eolentislabs.eolent.kernel.events

import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventEnvelopeFactoryTest {
    private val shop =
        ManifestReader.read(
            """
            {
              "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
              "entities": [
                { "name": "Order", "sensitiveProperties": ["cardNumber", "isBlacklisted"] },
                { "name": "Catalog", "tenancy": "none" }
              ],
              "events": [
                { "name": "shop.order.placed", "direction": "publishes", "entity": "Order", "dataSchema": "schemas/order-placed.json" },
                { "name": "shop.catalog.changed", "direction": "publishes", "entity": "Catalog",
                  "dataSchema": "https://schemas.example.com/catalog-changed.json" },
                { "name": "billing.invoice.paid", "direction": "subscribes" }
              ]
            }
            """,
            "shop",
        )
    private val modules = ModuleSet.of(listOf(shop))
    private val now = Instant.parse("2026-11-19T09:30:12.123456789Z")
    private val clock = Clock.fixed(now, ZoneOffset.UTC)
    private val tenant = UUID.fromString("6b1f0f7e-3b0e-4b8c-8f6f-1a2d6f7c9e10")
    private val user = Caller(PrincipalKind.USER, UUID.fromString("2c4e6a80-1f3b-4d5c-8e7a-9b0c1d2e3f40"), tenant)
    private val trace = TraceContext("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01", "vendor=1")
    private val factory =
        EventEnvelopeFactory(
            modules,
            UuidV7Generator(clock),
            clock,
            EventOptions(URI("https://schemas.example.com/eolent/")),
            trace = { trace },
        )

    private data class OrderPlaced(
        val orderId: String,
        val total: String,
    )

    private data class OrderFlags(
        val orderId: String,
        val isUrgent: Boolean,
        val isPaid: Boolean?,
    )

    private data class OrderRisk(
        val isBlacklisted: Boolean,
    )

    @Test
    fun `a property that starts with is keeps its name`() {
        val event = TenantContext.run(tenant, user) { factory.create("shop.order.placed", OrderFlags("o-1", true, false)) }
        assertEquals(setOf("orderId", "isUrgent", "isPaid"), event.data.propertyNames().toSet())
    }

    @Test
    fun `a sensitive property that starts with is does not get out under another name`() {
        TenantContext.run(tenant, user) {
            assertFailsWith<InvalidEventException> { factory.create("shop.order.placed", OrderRisk(true)) }
        }
    }

    @Test
    fun `a mapper of the application follows the same names`() {
        val own =
            EventEnvelopeFactory(
                modules,
                UuidV7Generator(clock),
                clock,
                EventOptions(URI("https://schemas.example.com/eolent/")),
                trace = { trace },
                mapper = JsonMapper.builder().build(),
            )
        TenantContext.run(tenant, user) {
            assertTrue(own.create("shop.order.placed", OrderFlags("o-1", true, false)).data.has("isUrgent"))
            assertFailsWith<InvalidEventException> { own.create("shop.order.placed", OrderRisk(true)) }
        }
    }

    @Test
    fun `an event is stamped with the module, the time, the context and the trace`() {
        val event =
            TenantContext.run(tenant, user) {
                factory.create("shop.order.placed", OrderPlaced("o-1", "12.50"), subject = "o-1")
            }
        assertEquals("urn:eolent:module:shop", event.source)
        assertEquals("shop", event.module)
        assertEquals(Instant.parse("2026-11-19T09:30:12.123456Z"), event.time)
        assertEquals(EventContext(tenant, ActorType.USER, user.id), event.context)
        assertEquals(trace, event.trace)
        assertEquals("o-1", event.subject)
        assertEquals(URI("https://schemas.example.com/eolent/schemas/order-placed.json"), event.dataSchema)
        assertEquals("12.50", event.data.get("total").stringValue())
    }

    @Test
    fun `an event about data that is not tenant-scoped has no tenantid, even inside a tenant`() {
        val event = TenantContext.run(tenant, user) { factory.create("shop.catalog.changed", mapOf("items" to 3)) }
        assertNull(event.context.tenantId)
        assertEquals(URI("https://schemas.example.com/catalog-changed.json"), event.dataSchema)
    }

    @Test
    fun `an event about tenant-scoped data needs a tenant`() {
        val failure = assertFailsWith<InvalidEventException> { factory.create("shop.order.placed", mapOf("orderId" to "o-1")) }
        assertTrue("no tenant is established" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `only a declared published event can be created`() {
        assertFailsWith<InvalidEventException> { factory.create("shop.order.unknown", emptyMap<String, Any>(), eventContext = system()) }
        assertFailsWith<InvalidEventException> { factory.create("billing.invoice.paid", emptyMap<String, Any>(), eventContext = system()) }
    }

    @Test
    fun `data is a JSON object`() {
        val failure = assertFailsWith<InvalidEventException> { factory.create("shop.catalog.changed", listOf(1, 2)) }
        assertTrue("must be a JSON object" in failure.message.orEmpty(), failure.message)
    }

    @Test
    fun `data never carries a property the audit log redacts, at any depth`() {
        val context = system()
        for (data in listOf(
            mapOf("apiKey" to "x"),
            mapOf("customer" to mapOf("PASSWORD" to "x")),
            mapOf("lines" to listOf(mapOf("accessToken" to "x"))),
            mapOf("cardnumber" to "x"),
        )) {
            assertFailsWith<InvalidEventException>(data.toString()) { factory.create("shop.order.placed", data, eventContext = context) }
        }
        // The audit log also redacts names ending in "hash"; events keep the specification's rule.
        factory.create("shop.order.placed", mapOf("contentHash" to "x"), eventContext = context)
    }

    @Test
    fun `an agent's events carry the user it acts for`() {
        val agent = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = user.id)
        val event = TenantContext.run(tenant, agent) { factory.create("shop.order.placed", emptyMap<String, Any>()) }
        assertEquals(EventContext(tenant, ActorType.AGENT, agent.id, user.id), event.context)
    }

    @Test
    fun `a host principal is a user actor and a job is the system`() {
        val host = Caller(PrincipalKind.HOST, UUID.randomUUID())
        assertEquals(EventContext(tenant, ActorType.USER, host.id), EventContext.of(tenant, host))
        assertEquals(EventContext(tenant, ActorType.SYSTEM), TenantContext.inTenant(tenant) { EventContextAccessor.AMBIENT.current() })
        assertEquals(EventContext.SYSTEM, EventContextAccessor.AMBIENT.current())
    }

    @Test
    fun `the actor rules hold for every context`() {
        assertFailsWith<IllegalArgumentException> { EventContext(null, ActorType.USER) }
        assertFailsWith<IllegalArgumentException> { EventContext(null, ActorType.SYSTEM, UUID.randomUUID()) }
        assertFailsWith<IllegalArgumentException> { EventContext(null, ActorType.AGENT, UUID.randomUUID()) }
        assertFailsWith<IllegalArgumentException> { EventContext(null, ActorType.USER, UUID.randomUUID(), UUID.randomUUID()) }
    }

    @Test
    fun `without a trace an event starts a new one`() {
        val untraced = EventEnvelopeFactory(modules, UuidV7Generator(clock), clock, EventOptions(URI("https://x.example/")))
        val event = untraced.create("shop.catalog.changed", emptyMap<String, Any>())
        assertTrue(TraceContext.isValidTraceparent(event.trace.traceparent), event.trace.traceparent)
        assertEquals(event.trace.traceparent.substring(3, 35), event.trace.traceId)
    }

    @Test
    fun `a relative dataSchema needs a base URI`() {
        val failure = assertFailsWith<IllegalArgumentException> { EventEnvelopeFactory(modules, UuidV7Generator(clock), clock) }
        assertTrue("relative dataSchema \"schemas/order-placed.json\"" in failure.message.orEmpty(), failure.message)
        assertEquals(
            listOf("the schema base URI \"schemas/\" is not absolute"),
            EventEnvelopeFactory.problems(modules, EventOptions(URI("schemas/"))),
        )
        assertTrue(
            EventEnvelopeFactory
                .problems(modules, EventOptions(URI("https://x.example/eolent")))
                .single()
                .endsWith("does not end with /, so resolving would drop its last segment"),
        )
    }

    @Test
    fun `the application's mapper turns its types into data`() {
        val mapper = JsonMapper.builder().build()
        val withMapper =
            EventEnvelopeFactory(modules, UuidV7Generator(clock), clock, EventOptions(URI("https://x.example/")), mapper = mapper)
        val tree = mapper.createObjectNode().put("items", 1)
        val event = withMapper.create("shop.catalog.changed", tree)
        assertEquals(tree, event.data)
        tree.put("items", 2)
        assertEquals(1, event.data.get("items").intValue(), "the envelope keeps its own copy")
    }

    private fun system() = EventContext(tenant, ActorType.SYSTEM)
}
