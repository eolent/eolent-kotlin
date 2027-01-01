package com.eolentislabs.eolent.kernel.audit

import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.loading.LoadScope
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.outbox.OutboxCollector
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Clock
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Without the audit module, which declares the audit events, the trail records nothing and does not fail. */
class AuditTrailWithoutAuditTest {
    private val modules =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """{ "manifestVersion": "0.2", "name": "shop", "version": "1.0.0", "entities": [{ "name": "Order" }] }""",
                    "shop",
                ),
            ),
        )
    private val ids = UuidV7Generator(Clock.systemUTC())
    private val events = EventEnvelopeFactory(modules, ids, Clock.systemUTC())
    private val trail = AuditTrail(modules, AuditEntryFactory(events, ids, Clock.systemUTC()))

    @Test
    fun `a change of an installed module's entity records nothing and does not throw`() {
        val outbox = OutboxCollector(events, ids)
        TenantContext.inTenant(UUID.randomUUID()) { trail.recordChange(outbox, "shop", "Order", AuditKind.CREATE, "o-1") }
        assertEquals(0, outbox.pending.size)
    }

    @Test
    fun `the entry of a load is refused inside the scope of one`() {
        val outbox = OutboxCollector(events, ids)
        LoadScope.run { assertFailsWith<IllegalStateException> { trail.recordLoad(outbox, "shop", "Order", 1) } }
    }

    @Test
    fun `a module that is not installed is still a programming error`() {
        val outbox = OutboxCollector(events, ids)
        assertFailsWith<IllegalArgumentException> { trail.recordChange(outbox, "nowhere", "Order", AuditKind.CREATE, "o-1") }
        assertFailsWith<IllegalArgumentException> { trail.recordChange(outbox, "shop", "Ordr", AuditKind.CREATE, "o-1") }
    }
}
