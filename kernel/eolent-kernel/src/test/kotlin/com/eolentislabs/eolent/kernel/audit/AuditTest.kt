package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.events.EventOptions
import com.eolentislabs.eolent.kernel.events.TraceContext
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.manifest.ModuleManifest
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.OutboxCollector
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Audit entries and their events. Every entry made here is checked against the hub's audit-entry.schema.json. */
class AuditTest {
    private val shop =
        ManifestReader.read(
            """
            {
              "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
              "entities": [
                { "name": "Order", "sensitiveProperties": ["cardNumber"] },
                { "name": "Catalog", "tenancy": "none" },
                { "name": "Draft", "auditing": false }
              ]
            }
            """,
            "shop",
        )
    private val modules = ModuleSet.of(listOf(example("audit.module.json"), shop))
    private val clock = Clock.fixed(Instant.parse("2026-12-02T10:00:00.123456Z"), ZoneOffset.UTC)
    private val ids = UuidV7Generator(clock)
    private val trace = TraceContext("00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")
    private val events =
        EventEnvelopeFactory(
            modules,
            ids,
            clock,
            EventOptions(URI("https://raw.githubusercontent.com/eolent/eolent/main/spec/examples/")),
            trace = { trace },
        )
    private val factory = AuditEntryFactory(events, ids, clock, AuditOptions(maxChanges = 2))
    private val tenant = UUID.randomUUID()
    private val user = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val host = Caller(PrincipalKind.HOST, UUID.randomUUID())
    private val schema =
        SchemaRegistry
            .withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
            .getSchema(assertNotNull(javaClass.getResourceAsStream("/hub-spec/audit-entry.schema.json")))

    @Test
    fun `an import has one action entry with the count and no resource id`() {
        TenantContext.run(tenant, user) {
            val outbox = OutboxCollector(events, ids)
            val trail = AuditTrail(modules, factory)
            trail.recordImport(outbox, "shop", "Order", 3)
            trail.recordImport(outbox, "shop", "Draft", 3)

            val entry = entry(outbox.pending.single())
            assertEquals("action", text(entry, "/kind"))
            assertEquals("import", text(entry, "/action"))
            assertEquals("Shop.Order", text(entry, "/resource/type"))
            assertNull(text(entry, "/resource/id"))
            assertEquals(3, entry.get("count").intValue())
        }
    }

    private fun example(name: String): ModuleManifest =
        assertNotNull(javaClass.getResourceAsStream("/hub-examples/$name")).let { ManifestReader.read(it, name) }

    /** The entry of [event], after checking it against the schema and the event. */
    private fun entry(event: EventEnvelope): ObjectNode {
        val entry = event.data
        val errors = schema.validate(entry as JsonNode)
        assertTrue(errors.isEmpty(), "$entry: $errors")
        assertEquals(event.id.toString(), entry.get("id").stringValue())
        assertEquals(event.trace.traceId, entry.get("traceId").stringValue())
        assertEquals("urn:eolent:module:audit", event.source)
        val tenantId = entry.get("tenantId")
        assertEquals(if (tenantId.isNull) AuditEntryFactory.HOST_ENTRY_EVENT else AuditEntryFactory.ENTRY_EVENT, event.type)
        assertEquals(if (tenantId.isNull) null else UUID.fromString(tenantId.stringValue()), event.context.tenantId)
        return entry
    }

    private fun text(
        node: JsonNode,
        pointer: String,
    ): String? = node.at(pointer).takeIf { it.isString }?.stringValue()

    @Test
    fun `a change entry has the actor, tenant, resource, operation and change set`() {
        val changes = AuditChanges.between(null, json("""{ "number": "A-1", "note": null }"""))
        val event =
            TenantContext.run(tenant, user) {
                AuditOperation.run("shopOrdersCreate") { factory.createChange(AuditKind.CREATE, "Shop.Order", "o-1", tenant, changes) }
            }
        val entry = entry(event)
        assertEquals("create", text(entry, "/kind"))
        assertEquals("succeeded", text(entry, "/outcome"))
        assertEquals(user.id.toString(), text(entry, "/actor/id"))
        assertEquals("user", text(entry, "/actor/type"))
        assertNull(entry.get("actor").get("level"))
        assertEquals("Shop.Order", text(entry, "/resource/type"))
        assertEquals("o-1", text(entry, "/resource/id"))
        assertEquals("shopOrdersCreate", text(entry, "/operation"))
        assertEquals("2026-12-02T10:00:00.123Z", text(entry, "/occurredAt"))
        assertEquals("""[{"path":"/number","new":"A-1"}]""", entry.get("changes").toString())
        assertFalse(entry.has("onBehalfOf"))
    }

    @Test
    fun `an entry is never filed under a tenant other than the current one`() {
        assertFailsWith<IllegalArgumentException> {
            TenantContext.run(tenant, user) { factory.createChange(AuditKind.UPDATE, "Shop.Order", "o-1", UUID.randomUUID()) }
        }
        assertFailsWith<IllegalArgumentException> { factory.createChange(AuditKind.UPDATE, "Shop.Order", "o-1", tenant) }
    }

    @Test
    fun `the purge of a deleted record is a delete that names its action, no other delete does`() {
        val entry =
            entry(TenantContext.run(tenant, user) { factory.createChange(AuditKind.DELETE, "Shop.Order", "o-1", tenant, action = "purge") })
        assertEquals("delete", text(entry, "/kind"))
        assertEquals("purge", text(entry, "/action"))
        assertFailsWith<IllegalArgumentException> {
            TenantContext.run(tenant, user) { factory.createChange(AuditKind.DELETE, "Shop.Order", "o-1", tenant, action = "other") }
        }
    }

    @Test
    fun `a change to data of no tenant is a host entry, also inside a tenant`() {
        val entry = entry(TenantContext.run(tenant, user) { factory.createChange(AuditKind.UPDATE, "Shop.Catalog", "c-1", null) })
        assertTrue(entry.get("tenantId").isNull)
    }

    @Test
    fun `a host principal acting in a tenant is marked as a host, and an agent names its user`() {
        val hostEntry = entry(TenantContext.run(tenant, host) { factory.createChange(AuditKind.DELETE, "Shop.Order", "o-1", tenant) })
        assertEquals("host", text(hostEntry, "/actor/level"))
        val agent = Caller(PrincipalKind.AGENT, UUID.randomUUID(), tenant, onBehalfOf = user.id)
        val agentEntry = entry(TenantContext.run(tenant, agent) { factory.createChange(AuditKind.UPDATE, "Shop.Order", "o-1", tenant) })
        assertEquals("agent", text(agentEntry, "/actor/type"))
        assertEquals(user.id.toString(), text(agentEntry, "/onBehalfOf/id"))
        val system = entry(TenantContext.inTenant(tenant) { factory.createChange(AuditKind.UPDATE, "Shop.Order", "o-1", tenant) })
        assertEquals("system", text(system, "/actor/type"))
        assertNull(system.get("actor").get("id"))
    }

    @Test
    fun `a long change set is cut and says so, and a too long resource id is left out`() {
        val changes = AuditChanges.between(null, json("""{ "a": 1, "b": 2, "c": 3 }"""))
        val entry =
            entry(
                TenantContext.run(tenant, user) { factory.createChange(AuditKind.CREATE, "Shop.Order", "x".repeat(201), tenant, changes) },
            )
        assertEquals(2, entry.get("changes").size())
        assertTrue(entry.get("changesTruncated").booleanValue())
        assertNull(entry.get("resource").get("id"))
    }

    @Test
    fun `only the kinds of a change make a change entry, and an action entry names its action`() {
        TenantContext.run(tenant, user) {
            assertFailsWith<IllegalArgumentException> { factory.createChange(AuditKind.READ, "Shop.Order", null, tenant) }
            assertFailsWith<IllegalArgumentException> { factory.createChange(AuditKind.ACTION, "Shop.Order", "o-1", tenant) }
            val entry = entry(factory.createChange(AuditKind.ACTION, "Shop.Order", "o-1", tenant, action = "cancel"))
            assertEquals("cancel", text(entry, "/action"))
        }
    }

    @Test
    fun `an opening is a read entry of a resource, with the actor and no change set`() {
        val entry = entry(TenantContext.run(tenant, user) { factory.createRead("Files.StoredFile", "f-1", tenant) })
        assertEquals("read", text(entry, "/kind"))
        assertEquals("succeeded", text(entry, "/outcome"))
        assertEquals("Files.StoredFile", text(entry, "/resource/type"))
        assertEquals("f-1", text(entry, "/resource/id"))
        assertEquals(user.id.toString(), text(entry, "/actor/id"))
        assertFalse(entry.has("changes"))
    }

    @Test
    fun `a denied entry names the entity but no id, and a summary counts what was not recorded`() {
        val denied = entry(factory.createDenied(user, tenant, AuditKind.READ, "shopOrdersGet", "Shop.Order"))
        assertEquals("denied", text(denied, "/outcome"))
        assertEquals("""{"type":"Shop.Order"}""", denied.get("resource").toString())
        val summary = entry(factory.createDenied(user, null, AuditKind.CREATE, "shopOrdersCreate", "Shop.Order", suppressed = 7))
        assertEquals(7, summary.get("suppressed").intValue())
        assertFalse(summary.has("resource"))
        assertTrue(summary.get("tenantId").isNull)
    }

    @Test
    fun `an accepted tenant switch is a host user in the tenant, with no resource`() {
        val entry = entry(factory.createTenantSwitch(host, tenant, "shopOrdersList"))
        assertEquals("tenantSwitch", text(entry, "/kind"))
        assertEquals("host", text(entry, "/actor/level"))
        assertEquals(tenant.toString(), text(entry, "/tenantId"))
        assertFalse(entry.has("resource"))
        assertFailsWith<IllegalArgumentException> { factory.createTenantSwitch(user, tenant, null) }
    }

    @Test
    fun `the trail records audited entities in the outbox, in the current tenant`() {
        val trail = AuditTrail(modules, factory)
        val outbox = OutboxCollector(events, ids)
        TenantContext.run(tenant, user) {
            trail.recordAction(outbox, "shop", "Order", "o-1", "cancel")
            trail.recordChange(outbox, "shop", "Draft", AuditKind.CREATE, "d-1")
            trail.recordChange(outbox, "shop", "Catalog", AuditKind.UPDATE, "c-1")
        }
        assertEquals(2, outbox.pending.size, "Draft turns auditing off")
        assertEquals(tenant, outbox.pending[0].context.tenantId)
        assertNull(outbox.pending[1].context.tenantId)
        assertFailsWith<TenantRequiredException> { trail.recordAction(outbox, "shop", "Order", "o-1", "cancel") }
        assertFailsWith<IllegalArgumentException> { trail.recordAction(outbox, "shop", "Order", "o-1", "can cel") }
        assertFailsWith<IllegalArgumentException> { trail.recordAction(outbox, "shop", "Invoice", "o-1", "cancel") }
        assertFailsWith<IllegalArgumentException> { trail.recordAction(outbox, "billing", "Order", "o-1", "cancel") }
    }

    private fun json(text: String): ObjectNode =
        tools.jackson.databind.json.JsonMapper
            .builder()
            .build()
            .readTree(text) as ObjectNode
}
