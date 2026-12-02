package com.eolentislabs.eolent.kernel.outbox

import com.eolentislabs.eolent.kernel.events.ActorType
import com.eolentislabs.eolent.kernel.events.EventContext
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.events.InvalidEventException
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.manifest.ManifestReader
import com.eolentislabs.eolent.kernel.modules.ModuleSet
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OutboxTest {
    private val modules =
        ModuleSet.of(
            listOf(
                ManifestReader.read(
                    """
                    {
                      "manifestVersion": "0.2", "name": "shop", "version": "1.0.0",
                      "entities": [{ "name": "Order" }, { "name": "Catalog", "tenancy": "none" }],
                      "events": [
                        { "name": "shop.order.placed", "direction": "publishes", "entity": "Order" },
                        { "name": "shop.catalog.changed", "direction": "publishes", "entity": "Catalog" }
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
            override fun getZone() = ZoneOffset.UTC

            override fun withZone(zone: java.time.ZoneId?) = this

            override fun instant() = now
        }
    private val ids = UuidV7Generator(clock)
    private val factory = EventEnvelopeFactory(modules, ids, clock)
    private val tenant = UUID.randomUUID()

    @Test
    fun `the collector records published events until it is cleared`() {
        val outbox = OutboxCollector(factory, ids)
        val event = TenantContext.inTenant(tenant) { outbox.publish("shop.order.placed", mapOf("orderId" to "o-1"), "o-1") }
        outbox.add(factory.create("shop.catalog.changed", emptyMap<String, Any>()))
        assertEquals(listOf(event.id), outbox.pending.take(1).map { it.id })
        assertEquals(2, outbox.pending.size)
        outbox.clear()
        assertTrue(outbox.pending.isEmpty())
    }

    @Test
    fun `a deferred event keeps the id, context and trace of the code that recorded it`() {
        val outbox = OutboxCollector(factory, ids)
        var number: String? = null
        val id = TenantContext.inTenant(tenant) { outbox.publishAfterNumbering("shop.order.placed", "o-1") { mapOf("number" to number) } }
        assertEquals(id, outbox.deferred.single().id)
        number = "2026-0001"
        // Built later, outside the tenant: the save runs on whatever thread commits.
        val event = outbox.deferred.single().build()
        assertEquals(id, event.id)
        assertEquals(EventContext(tenant, ActorType.SYSTEM), event.context)
        assertEquals("2026-0001", event.data.get("number").stringValue())
        // The trace was taken when the event was recorded (here a new one, as there is no traced request).
        assertEquals(
            event.trace,
            outbox.deferred
                .single()
                .build()
                .trace,
        )
    }

    @Test
    fun `a deferred event of an undeclared type is refused when it is recorded`() {
        val outbox = OutboxCollector(factory, ids)
        assertFailsWith<InvalidEventException> { outbox.publishAfterNumbering("shop.order.unknown") { emptyMap<String, Any>() } }
        assertTrue(outbox.deferred.isEmpty())
    }

    @Test
    fun `the dispatcher delivers to the subscribers of the type, in the event's tenant`() {
        val store = MemoryStore()
        val seen = mutableListOf<Pair<String, UUID?>>()
        val subscriber = subscriber("shop.order.placed") { seen += it.type to TenantContext.currentTenantId }
        val other = subscriber("billing.invoice.paid") { error("not for this subscriber") }
        store.add(TenantContext.inTenant(tenant) { factory.create("shop.order.placed", emptyMap<String, Any>()) })
        store.add(factory.create("shop.catalog.changed", emptyMap<String, Any>()))
        val dispatcher = OutboxDispatcher(store, listOf(subscriber, other), clock = clock)

        assertEquals(2, dispatcher.dispatchDue())
        assertEquals(listOf("shop.order.placed" to tenant), seen)
        assertTrue(store.rows.values.all { it.delivered != null })
        assertEquals(0, dispatcher.dispatchDue())
    }

    @Test
    fun `a failed delivery is retried later with a growing delay, and kept as dead after the last attempt`() {
        val store = MemoryStore()
        var calls = 0
        val failing =
            subscriber("shop.catalog.changed") {
                calls++
                error("down")
            }
        val event = factory.create("shop.catalog.changed", emptyMap<String, Any>())
        store.add(event)
        val options = OutboxOptions(maxAttempts = 3, baseRetryDelay = Duration.ofSeconds(1), maxRetryDelay = Duration.ofSeconds(60))
        val dispatcher = OutboxDispatcher(store, listOf(failing), options, clock)

        assertEquals(1, dispatcher.dispatchDue())
        assertEquals(now + Duration.ofSeconds(1), store.rows.getValue(event.id).retryAt)
        assertEquals(0, dispatcher.dispatchDue(), "not due before the retry time")
        now += Duration.ofSeconds(1)
        dispatcher.dispatchDue()
        assertEquals(now + Duration.ofSeconds(2), store.rows.getValue(event.id).retryAt)
        now += Duration.ofSeconds(2)
        dispatcher.dispatchDue()
        val row = store.rows.getValue(event.id)
        assertTrue(row.dead)
        assertEquals("IllegalStateException: down", row.reason)
        assertEquals(3, calls)
        now += Duration.ofDays(1)
        assertEquals(0, dispatcher.dispatchDue(), "a dead message is never due")
    }

    @Test
    fun `a message that is not an event counts as a failed attempt`() {
        val store = MemoryStore()
        val id = UUID.randomUUID()
        store.rows[id] = Row(OutboxMessage(id, "shop.catalog.changed", null, "{}", now))
        OutboxDispatcher(store, emptyList(), OutboxOptions(maxAttempts = 1), clock).dispatchDue()
        assertTrue(store.rows.getValue(id).dead)
    }

    @Test
    fun `the delay doubles and stops at the maximum, without overflowing`() {
        val options = OutboxOptions(baseRetryDelay = Duration.ofDays(365), maxRetryDelay = Duration.ofDays(36500))
        val dispatcher = OutboxDispatcher(MemoryStore(), emptyList(), options, clock)
        assertEquals(Duration.ofDays(365), dispatcher.backoff(1))
        assertEquals(Duration.ofDays(730), dispatcher.backoff(2))
        assertEquals(Duration.ofDays(36500), dispatcher.backoff(Int.MAX_VALUE))
    }

    @Test
    fun `pruning deletes delivered messages past retention, batch by batch, and is off at zero`() {
        val store = MemoryStore()
        repeat(5) {
            val event = factory.create("shop.catalog.changed", emptyMap<String, Any>())
            store.add(event)
            store.markDelivered(event.id, now - Duration.ofDays(8))
        }
        store.add(factory.create("shop.catalog.changed", emptyMap<String, Any>()))
        assertEquals(0, OutboxDispatcher(store, emptyList(), OutboxOptions(retainDelivered = Duration.ZERO), clock).pruneDelivered())
        assertEquals(5, OutboxDispatcher(store, emptyList(), OutboxOptions(pruneBatchSize = 2), clock).pruneDelivered())
        assertEquals(1, store.rows.size, "the undelivered message stays")
    }

    @Test
    fun `a round or a pruning started inside a tenant or caller scope is refused before any message is read`() {
        val store = MemoryStore()
        store.add(factory.create("shop.catalog.changed", emptyMap<String, Any>()))
        val dispatcher = OutboxDispatcher(store, emptyList(), clock = clock)
        assertFailsWith<IllegalStateException> { TenantContext.inTenant(tenant) { dispatcher.dispatchDue() } }
        assertFailsWith<IllegalStateException> { TenantContext.inTenant(tenant) { dispatcher.pruneDelivered() } }
        val row = store.rows.values.single()
        assertEquals(0, row.message.attempts)
        assertNull(row.delivered)
        assertEquals(1, dispatcher.dispatchDue())
    }

    @Test
    fun `a subscriber of an event without a tenant has none`() {
        val event = factory.create("shop.catalog.changed", emptyMap<String, Any>())
        assertNull(EventDeliveryScope.TENANT.run(event) { TenantContext.currentTenantId })
        assertFailsWith<IllegalArgumentException> { OutboxOptions(batchSize = 0) }
    }

    private fun subscriber(
        type: String,
        handle: (EventEnvelope) -> Unit,
    ) = object : EventSubscriber {
        override val eventTypes = setOf(type)

        override fun handle(envelope: EventEnvelope) = handle(envelope)
    }

    private class Row(
        var message: OutboxMessage,
        var delivered: Instant? = null,
        var retryAt: Instant? = null,
        var dead: Boolean = false,
        var reason: String? = null,
    )

    private inner class MemoryStore : OutboxStore {
        val rows = linkedMapOf<UUID, Row>()

        fun add(event: EventEnvelope) {
            rows[event.id] = Row(OutboxMessage.of(event, now))
        }

        override fun due(
            batchSize: Int,
            now: Instant,
        ) = rows.values
            .filter { it.delivered == null && !it.dead && (it.retryAt ?: Instant.MIN) <= now }
            .take(batchSize)
            .map { it.message }

        override fun markDelivered(
            id: UUID,
            at: Instant,
        ) {
            rows.getValue(id).delivered = at
        }

        override fun markFailed(
            id: UUID,
            attempts: Int,
            reason: String,
            retryAt: Instant,
            dead: Boolean,
        ) {
            val row = rows.getValue(id)
            row.message = row.message.copy(attempts = attempts)
            row.retryAt = retryAt
            row.dead = dead
            row.reason = reason
        }

        override fun pruneDelivered(
            deliveredBefore: Instant,
            batchSize: Int,
        ): Int {
            val old = rows.filterValues { it.delivered?.isBefore(deliveredBefore) == true }.keys.take(batchSize)
            old.forEach(rows::remove)
            return old.size
        }
    }
}
