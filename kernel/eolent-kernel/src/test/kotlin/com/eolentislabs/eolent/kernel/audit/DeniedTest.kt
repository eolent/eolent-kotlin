package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.events.EventOptions
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.security.Caller
import com.eolentislabs.eolent.kernel.security.PrincipalKind
import com.eolentislabs.eolent.kernel.tenancy.TenantDirectory
import com.eolentislabs.eolent.kernel.tenancy.TenantInfo
import com.eolentislabs.eolent.kernel.tenancy.TenantStatus
import java.net.URI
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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeniedTest {
    private var now = Instant.parse("2026-12-02T10:00:00Z")
    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this

            override fun instant(): Instant = now
        }
    private val modules =
        ModuleSet.of(
            listOf(
                assertNotNull(javaClass.getResourceAsStream("/hub-examples/audit.module.json")).let { ManifestReader.read(it, "audit") },
                ManifestReader.read(
                    """
                    {
                      "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                      "entities": [{ "name": "Order" }],
                      "operations": [
                        { "operationId": "shopOrdersCreate", "method": "POST", "path": "/api/v1/orders", "entity": "Order" },
                        { "operationId": "shopStatus", "method": "GET", "path": "/api/v1/shop-status", "tenancy": "none" }
                      ]
                    }
                    """,
                    "shop",
                ),
            ),
        )
    private val ids = UuidV7Generator(clock)
    private val events = EventEnvelopeFactory(modules, ids, clock, EventOptions(URI("https://x.example/spec/examples/")))
    private val factory = AuditEntryFactory(events, ids, clock)
    private val limiter = DeniedAuditLimiter(AuditOptions(deniedPerMinute = 2))
    private val written = mutableListOf<EventEnvelope>()
    private var failWrites = false
    private val writer =
        OutboxWriter { envelopes ->
            check(!failWrites) { "the outbox is down" }
            written += envelopes
        }
    private val tenant = UUID.randomUUID()
    private val user = Caller(PrincipalKind.USER, UUID.randomUUID(), tenant)
    private val host = Caller(PrincipalKind.HOST, UUID.randomUUID())
    private val existing = TenantInfo(UUID.randomUUID(), "acme", TenantStatus.ACTIVE)
    private val directory =
        object : TenantDirectory {
            override fun findById(id: UUID) = existing.takeIf { it.id == id }

            override fun findBySlug(slug: String) = existing.takeIf { it.slug == slug }
        }

    private fun entry(index: Int) = written[index].data

    @Test
    fun `the limiter records the first attempts of a minute, counts the rest and summarises them on the next attempt`() {
        repeat(5) { limiter.admit(user, tenant, AuditKind.READ, "op$it", now).also { d -> assertEquals(it < 2, d.record) } }
        now += Duration.ofSeconds(59)
        assertFalse(limiter.admit(user, tenant, AuditKind.READ, "late", now).record)
        now += Duration.ofSeconds(1)
        val next = limiter.admit(user, null, AuditKind.CREATE, "new", now)
        assertTrue(next.record)
        assertEquals(DeniedAuditLimiter.Suppressed(user, 4, tenant, AuditKind.READ, "late"), next.summary)
        // Another actor has a window of its own.
        assertTrue(limiter.admit(host, null, AuditKind.READ, null, now).record)
    }

    @Test
    fun `a window with nothing suppressed gives no summary`() {
        limiter.admit(user, tenant, AuditKind.READ, null, now)
        now += Duration.ofMinutes(2)
        assertNull(limiter.admit(user, tenant, AuditKind.READ, null, now).summary)
    }

    @Test
    fun `the recorder writes a denied entry with the kind of the attempt and the entity of its operation`() {
        val recorder = DeniedAuditRecorder(modules, factory, limiter, writer, clock)
        recorder.record(DeniedAttempt(user, tenant, "shopOrdersCreate", "POST", "/api/v1/orders"))
        recorder.record(DeniedAttempt(user, null, "shopStatus", "GET", "/api/v1/shop-status"))
        recorder.record(DeniedAttempt(user, tenant, null, "POST", "/api/v1/orders/1/actions/cancel"))
        assertEquals(2, written.size, "the third attempt is over the limit")
        assertEquals("create", entry(0).get("kind").stringValue())
        assertEquals("Shop.Order", entry(0).at("/resource/type").stringValue())
        assertEquals("read", entry(1).get("kind").stringValue())
        assertFalse(entry(1).has("resource"))
        assertEquals(AuditEntryFactory.HOST_ENTRY_EVENT, written[1].type)

        now += Duration.ofMinutes(1)
        recorder.record(DeniedAttempt(user, tenant, null, "PATCH", "/api/v1/orders/1"))
        assertEquals(1, entry(2).get("suppressed").intValue())
        assertEquals("action", entry(2).get("kind").stringValue(), "the summary has the kind of the last unrecorded attempt")
        assertEquals("update", entry(3).get("kind").stringValue())
    }

    @Test
    fun `a denied entry that cannot be written changes nothing for the caller`() {
        failWrites = true
        DeniedAuditRecorder(modules, factory, limiter, writer, clock).record(DeniedAttempt(user, tenant, null, "GET", "/x"))
        TenantSwitchAuditor(factory, writer, limiter, directory, clock).recordRefused(host, NamedTenant(slug = "acme"), null)
        assertTrue(written.isEmpty())
    }

    @Test
    fun `the summary of a window is written even when the attempt's own entry cannot be built`() {
        // The third id is the attempt's own entry after the summary: its build fails.
        var calls = 0
        val failingIds =
            com.eolentislabs.eolent.kernel.ids.IdGenerator {
                check(++calls != 3) { "no id" }
                ids.next()
            }
        val failing = AuditEntryFactory(events, failingIds, clock)
        val recorder = DeniedAuditRecorder(modules, failing, DeniedAuditLimiter(AuditOptions(deniedPerMinute = 1)), writer, clock)
        repeat(2) { recorder.record(DeniedAttempt(user, tenant, null, "GET", "/x")) }
        now += Duration.ofMinutes(1)
        recorder.record(DeniedAttempt(user, tenant, null, "GET", "/x"))
        assertEquals(2, written.size)
        assertEquals(1, entry(1).get("suppressed").intValue())
    }

    @Test
    fun `a refused switch is filed under the named tenant when it exists and under none otherwise`() {
        val auditor = TenantSwitchAuditor(factory, writer, DeniedAuditLimiter(), directory, clock)
        auditor.recordRefused(host, NamedTenant(tenantId = existing.id), "shopOrdersCreate")
        auditor.recordRefused(host, NamedTenant(slug = "nobody"), null)
        assertEquals(existing.id, written[0].context.tenantId)
        assertEquals("tenantSwitch", entry(0).get("kind").stringValue())
        assertEquals("denied", entry(0).get("outcome").stringValue())
        assertEquals("host", entry(0).at("/actor/level").stringValue())
        assertTrue(entry(1).get("tenantId").isNull)
        assertEquals(AuditEntryFactory.HOST_ENTRY_EVENT, written[1].type)
    }

    @Test
    fun `an accepted switch that cannot be recorded fails the request`() {
        val auditor = TenantSwitchAuditor(factory, writer, limiter, directory, clock)
        auditor.recordAccepted(host, tenant, null)
        assertEquals("succeeded", entry(0).get("outcome").stringValue())
        failWrites = true
        assertFailsWith<IllegalStateException> { auditor.recordAccepted(host, tenant, null) }
    }
}
