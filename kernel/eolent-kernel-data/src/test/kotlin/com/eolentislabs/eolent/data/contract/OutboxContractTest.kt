package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.data.OutboxDispatchLoop
import com.eolentislabs.eolent.data.OutboxSignal
import com.eolentislabs.eolent.kernel.events.EventEnvelope
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.outbox.EventSubscriber
import com.eolentislabs.eolent.kernel.outbox.OutboxDispatcher
import com.eolentislabs.eolent.kernel.outbox.OutboxOptions
import com.eolentislabs.eolent.kernel.outbox.OutboxStore
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The shared data contract of the outbox table: delivery, retries, dead events and pruning, on every database. */
@SpringBootTest(classes = [ContractApp::class])
class OutboxContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val store: OutboxStore,
        private val jdbc: JdbcTemplate,
        private val signal: OutboxSignal,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()

        // The dispatcher's clock; the rows are written with the system clock, so it starts a little later.
        private var now: Instant = Instant.now().plusSeconds(1).truncatedTo(ChronoUnit.MICROS)
        private val clock =
            object : Clock() {
                override fun getZone(): ZoneId = ZoneOffset.UTC

                override fun withZone(zone: ZoneId?): Clock = this

                override fun instant(): Instant = now
            }

        private val options = OutboxOptions(maxAttempts = 3, baseRetryDelay = Duration.ofSeconds(10), retainDelivered = Duration.ofDays(1))

        private class Recorder(
            var failing: Boolean = false,
        ) : EventSubscriber {
            override val eventTypes = setOf(ContractApp.NOTE_CREATED)
            val seen = mutableListOf<Pair<UUID, UUID?>>()

            override fun handle(envelope: EventEnvelope) {
                seen += envelope.id to TenantContext.currentTenantId
                if (failing) error("the subscriber failed")
            }
        }

        @BeforeEach
        fun clear() {
            jdbc.update("delete from eolent_outbox")
        }

        private fun publish(subject: String = "s"): UUID =
            TenantContext.inTenant(tenant) {
                unitOfWork.run { outbox -> outbox.publish(ContractApp.NOTE_CREATED, mapOf("subject" to subject), subject).id }
            }

        private fun column(
            id: UUID,
            name: String,
        ): Any? = jdbc.queryForMap("select $name from eolent_outbox where id = ?", ContractDatabase.bind(id))[name]

        @Test
        fun `a committed event is delivered once, in its tenant, and marked delivered`() {
            val id = publish()
            val recorder = Recorder()
            val dispatcher = OutboxDispatcher(store, listOf(recorder), options, clock)
            assertEquals(1, dispatcher.dispatchDue())
            assertEquals(listOf<Pair<UUID, UUID?>>(id to tenant), recorder.seen.toList())
            assertNotNull(column(id, "delivered_at"))
            assertEquals(0, dispatcher.dispatchDue())
        }

        @Test
        fun `a failed delivery is retried later, and dead after the last attempt`() {
            val id = publish()
            val recorder = Recorder(failing = true)
            val dispatcher = OutboxDispatcher(store, listOf(recorder), options, clock)
            assertEquals(1, dispatcher.dispatchDue())
            assertEquals(1, (column(id, "attempts") as Number).toInt())
            assertTrue(column(id, "last_error").toString().contains("the subscriber failed"))
            assertEquals(0, dispatcher.dispatchDue(), "not due again before its retry time")
            repeat(2) {
                now += Duration.ofMinutes(10)
                assertEquals(1, dispatcher.dispatchDue())
            }
            assertEquals(3, (column(id, "attempts") as Number).toInt())
            assertEquals(true, (column(id, "dead") as Any).let { it == true || (it as? Number)?.toInt() == 1 })
            now += Duration.ofDays(30)
            assertEquals(0, dispatcher.dispatchDue(), "a dead event waits for an operator")
            assertEquals(3, recorder.seen.size)
        }

        @Test
        fun `due events come oldest first, a batch at a time`() {
            val first = publish("a")
            val second = publish("b")
            val third = publish("c")
            val due = store.due(2, now)
            assertEquals(listOf(first, second), due.map { it.id })
            assertEquals(third, store.due(5, now).last().id)
        }

        @Test
        fun `pruning deletes only delivered events older than the retention`() {
            val old = publish("old")
            val recent = publish("recent")
            val waiting = publish("waiting")
            val dead = publish("dead")
            store.markDelivered(old, now - Duration.ofDays(3))
            store.markDelivered(recent, now)
            store.markFailed(dead, 3, "gone", now, dead = true)
            val dispatcher = OutboxDispatcher(store, emptyList(), options, clock)
            assertEquals(1, dispatcher.pruneDelivered())
            val left = jdbc.queryForList("select id from eolent_outbox").size
            assertEquals(3, left)
            assertEquals(
                0,
                jdbc.queryForObject("select count(*) from eolent_outbox where id = ?", Int::class.java, ContractDatabase.bind(old)),
            )
            listOf(recent, waiting, dead).forEach { assertNotNull(column(it, "id")) }
        }

        @Test
        fun `the dispatch loop delivers a committed event when the commit wakes it, not at the next poll`() {
            val recorder = Recorder()
            val delivered = java.util.concurrent.CountDownLatch(1)
            val waking =
                object : EventSubscriber by recorder {
                    override fun handle(envelope: EventEnvelope) {
                        recorder.handle(envelope)
                        delivered.countDown()
                    }
                }
            // A poll interval far longer than the test may take: only the signal can explain a quick delivery.
            val loop =
                OutboxDispatchLoop(
                    OutboxDispatcher(store, listOf(waking), options, Clock.systemUTC()),
                    options.batchSize,
                    signal,
                    pollInterval = Duration.ofMinutes(5),
                )
            loop.start()
            try {
                // The first round may still be running against an empty table; the commit wakes the next one.
                Thread.sleep(200)
                val id = publish()
                assertTrue(delivered.await(20, java.util.concurrent.TimeUnit.SECONDS), "not delivered after the commit")
                assertEquals(id, recorder.seen.single().first)
            } finally {
                loop.stop()
            }
            assertTrue(!loop.isRunning)
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
