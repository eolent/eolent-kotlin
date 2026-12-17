package com.eolentislabs.eolent.data.contract

import com.eolentislabs.eolent.kernel.audit.OutboxWriter
import com.eolentislabs.eolent.kernel.errors.PlatformErrors
import com.eolentislabs.eolent.kernel.errors.PlatformException
import com.eolentislabs.eolent.kernel.events.EventEnvelopeFactory
import com.eolentislabs.eolent.kernel.ids.UuidV7Generator
import com.eolentislabs.eolent.kernel.persistence.ConcurrencyConflictException
import com.eolentislabs.eolent.kernel.persistence.UniqueViolationException
import com.eolentislabs.eolent.kernel.persistence.UnitOfWork
import com.eolentislabs.eolent.kernel.tenancy.TenantContext
import com.eolentislabs.eolent.kernel.tenancy.TenantRequiredException
import jakarta.persistence.EntityManager
import org.junit.jupiter.api.BeforeEach
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The shared data contract of the unit of work (hub spec/events.md section 5): the change and its events commit together
 * or not at all, and every failure comes out typed. Every database of the CI matrix runs it.
 */
@SpringBootTest(classes = [ContractApp::class])
class UnitOfWorkContractTest
    @Autowired
    constructor(
        private val unitOfWork: UnitOfWork,
        private val em: EntityManager,
        private val tx: TransactionTemplate,
        private val jdbc: JdbcTemplate,
        private val writer: OutboxWriter,
        private val events: EventEnvelopeFactory,
        private val deletions: NoteDeletions,
    ) {
        private val ids = UuidV7Generator(Clock.systemUTC())
        private val tenant = ids.next()

        @BeforeEach
        fun clear() {
            for (table in listOf(
                "contract_note",
                "contract_label",
                "contract_counter",
                "contract_invoice",
                "eolent_outbox",
            )) {
                jdbc.update("delete from $table")
            }
        }

        private fun count(
            table: String,
            where: String = "1 = 1",
        ): Int = jdbc.queryForObject("select count(*) from $table where $where", Int::class.java)!!

        private fun note(code: String = "C-" + UUID.randomUUID().toString().take(8)) =
            ContractNote(ids.next(), "title", code, Instant.now())

        private fun <T> inTenant(block: () -> T): T = TenantContext.inTenant(tenant, block)

        private fun create(): UUID = inTenant { unitOfWork.run { note().also(em::persist).id } }

        // Another writer changes the note in between, on its own thread and transaction, as a concurrent request would.
        private fun changeElsewhere(
            id: UUID,
            title: String = "theirs",
        ) {
            Executors.newVirtualThreadPerTaskExecutor().use { other ->
                other.submit { inTenant { unitOfWork.run { em.find(ContractNote::class.java, id).title = title } } }.get()
            }
        }

        @Test
        fun `the change and its events commit together, with the tenant of the event`() {
            val id =
                inTenant {
                    unitOfWork.run { outbox ->
                        val note = note().also(em::persist)
                        outbox.publish(ContractApp.NOTE_CREATED, mapOf("id" to note.id.toString()), note.id.toString())
                        note.id
                    }
                }
            assertEquals(1, count("contract_note"))
            val row = jdbc.queryForMap("select type, json from eolent_outbox")
            assertEquals(ContractApp.NOTE_CREATED, row["type"])
            assertTrue(row["json"].toString().contains(id.toString()))
            assertEquals(
                1,
                jdbc.queryForObject(
                    "select count(*) from eolent_outbox where tenant_id = ?",
                    Int::class.java,
                    ContractDatabase.bind(tenant),
                ),
            )
        }

        @Test
        fun `a failure rolls back the change and its events`() {
            assertFailsWith<IllegalStateException> {
                inTenant {
                    unitOfWork.run { outbox ->
                        val note = note().also(em::persist)
                        outbox.publish(ContractApp.NOTE_CREATED, mapOf("id" to note.id.toString()))
                        error("the use case failed")
                    }
                }
            }
            assertEquals(0, count("contract_note"))
            assertEquals(0, count("eolent_outbox"))
        }

        @Test
        fun `an event built after numbering is saved in the same transaction with the id given when it was recorded`() {
            var built = 0
            val eventId =
                inTenant {
                    unitOfWork.run { outbox ->
                        em.persist(note())
                        outbox.publishAfterNumbering(ContractApp.NOTE_CREATED) {
                            built++
                            mapOf("number" to "N-1")
                        }
                    }
                }
            assertEquals(1, built)
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_outbox where id = ?", Int::class.java, ContractDatabase.bind(eventId)),
            )
        }

        @Test
        fun `a row changed by another writer after it was read is a concurrency conflict`() {
            val id = create()
            assertFailsWith<ConcurrencyConflictException> {
                inTenant {
                    unitOfWork.run {
                        val mine = em.find(ContractNote::class.java, id)
                        changeElsewhere(id)
                        mine.title = "mine"
                    }
                }
            }
            assertEquals(1, count("contract_note", "title = 'theirs'"))
        }

        @Test
        fun `a use case without a precondition is run again from a fresh read after a lost race`() {
            val id = create()
            val attempts = AtomicInteger()
            inTenant {
                unitOfWork.runRetryingConflicts {
                    val mine = em.find(ContractNote::class.java, id)
                    if (attempts.incrementAndGet() == 1) changeElsewhere(id)
                    mine.title = mine.title + "+mine"
                }
            }
            assertEquals(2, attempts.get())
            assertEquals(1, count("contract_note", "title = 'theirs+mine'"))
        }

        // The shape of a use case that calls an outside service between two commits (hub plan client-of-an-outside-service,
        // decision 9): the application layer has only the UnitOfWork port, and runRetryingConflicts is its conflict helper.
        // It commits "in flight", calls out with no transaction open, and commits the result: the second commit loses a
        // race and is repeated without repeating the call.
        @Test
        fun `a use case repeats the commit after an outside call through the port, not the call`() {
            val calls = AtomicInteger()
            val attempts = AtomicInteger()

            // The use case: commit "in flight", call out once with no transaction open, commit the answer. Were the call
            // moved into the second commit's work, the rival's change would make it run twice and the count below fail.
            fun bookThroughThePort(callOutside: () -> String) {
                val id =
                    inTenant {
                        unitOfWork.runRetryingConflicts { note().also { it.title = "in flight" }.also(em::persist).id }
                    }
                val answer = callOutside()
                inTenant {
                    unitOfWork.runRetryingConflicts {
                        val mine = em.find(ContractNote::class.java, id)
                        // Another writer (a refresh job) changes the row after this attempt read it.
                        if (attempts.incrementAndGet() == 1) changeElsewhere(id, "rival")
                        mine.title = answer
                    }
                }
            }

            bookThroughThePort { "confirmed-" + calls.incrementAndGet() }

            assertEquals(1, calls.get())
            assertEquals(2, attempts.get())
            assertEquals(1, count("contract_note", "title = 'confirmed-1'"))
        }

        @Test
        fun `contention that never ends is 503 Unavailable`() {
            val id = create()
            val failure =
                assertFailsWith<PlatformException> {
                    inTenant {
                        unitOfWork.runRetryingConflicts {
                            val mine = em.find(ContractNote::class.java, id)
                            // A new value every time: an unchanged value is no change, and Hibernate would write nothing.
                            changeElsewhere(id, "theirs-" + UUID.randomUUID())
                            mine.title = "mine"
                        }
                    }
                }
            assertEquals(PlatformErrors.UNAVAILABLE, failure.type)
            assertTrue(failure.cause is ConcurrencyConflictException)
        }

        @Test
        fun `serializable increments from concurrent writers lose none`() {
            val counter = ids.next()
            inTenant { unitOfWork.run { em.persist(ContractCounter(counter, 0)) } }
            val writers = 4
            val firstAttempts = CyclicBarrier(writers)
            val attempts = AtomicInteger()
            Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                val runs =
                    (1..writers).map {
                        pool.submit {
                            var first = true
                            inTenant {
                                unitOfWork.runSerializable {
                                    attempts.incrementAndGet()
                                    val row = em.find(ContractCounter::class.java, counter)
                                    // Every writer reads before any writes, in its first attempt: they all overlap.
                                    if (first) {
                                        first = false
                                        firstAttempts.await(30, TimeUnit.SECONDS)
                                    }
                                    row.hits += 1
                                }
                            }
                        }
                    }
                runs.forEach { it.get(2, TimeUnit.MINUTES) }
            }
            assertEquals(writers, inTenant { unitOfWork.run { em.find(ContractCounter::class.java, counter).hits } })
            assertTrue(attempts.get() > writers, "the overlapping writers should have repeated attempts: ${attempts.get()}")
        }

        @Test
        fun `a deadlock at the default isolation is 503 Unavailable for the writer the database ends, never 412`() {
            val first = create()
            val second = create()
            val bothLocked = CyclicBarrier(2)

            // Each writer locks one row, then waits for the other's: the database ends one of them.
            fun writer(
                lockFirst: UUID,
                thenLock: UUID,
            ): () -> Unit =
                {
                    inTenant {
                        unitOfWork.run {
                            em
                                .createQuery(
                                    "update ContractNote n set n.title = 'a' where n.id = :id",
                                ).setParameter("id", lockFirst)
                                .executeUpdate()
                            bothLocked.await(30, TimeUnit.SECONDS)
                            em
                                .createQuery(
                                    "update ContractNote n set n.title = 'b' where n.id = :id",
                                ).setParameter("id", thenLock)
                                .executeUpdate()
                        }
                    }
                }
            val outcomes =
                Executors.newVirtualThreadPerTaskExecutor().use { pool ->
                    listOf(pool.submit(writer(first, second)), pool.submit(writer(second, first))).map {
                        runCatching { it.get(2, TimeUnit.MINUTES) }.exceptionOrNull()?.cause
                    }
                }
            val failures = outcomes.filterNotNull()
            assertEquals(1, failures.size, "exactly one writer is ended: $outcomes")
            val failure = failures.single()
            assertTrue(failure is PlatformException && failure.type == PlatformErrors.UNAVAILABLE, "not 503: $failure")
        }

        @Test
        fun `a unique violation comes out typed, with the constraint`() {
            inTenant { unitOfWork.run { em.persist(note("SAME")) } }
            val failure = assertFailsWith<UniqueViolationException> { inTenant { unitOfWork.run { em.persist(note("SAME")) } } }
            assertEquals("uq_contract_note_tenant_code", failure.constraintName)
        }

        @Test
        fun `tenant-scoped data with no tenant comes out as TenantRequired`() {
            assertFailsWith<TenantRequiredException> { unitOfWork.run { em.persist(note()) } }
            assertEquals(0, count("contract_note"))
        }

        @Test
        fun `a unit of work refuses to run inside another transaction`() {
            assertFailsWith<IllegalStateException> { inTenant { tx.execute { unitOfWork.run { } } } }
        }

        @Test
        fun `the outbox writer commits on its own, whatever happens to the transaction around it`() {
            val envelope = inTenant { events.create(ContractApp.NOTE_CREATED, mapOf("id" to "x")) }
            assertFailsWith<IllegalStateException> {
                inTenant {
                    unitOfWork.run {
                        em.persist(note())
                        writer.write(listOf(envelope))
                        error("the use case failed")
                    }
                }
            }
            assertEquals(0, count("contract_note"))
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from eolent_outbox where id = ?", Int::class.java, ContractDatabase.bind(envelope.id)),
            )
        }

        @Test
        fun `a deleted entity goes to the deletion handlers before the save, and what they delete is saved with it`() {
            val kept = note()
            val gone = note()
            inTenant { unitOfWork.run { em.persist(kept) } }
            inTenant { unitOfWork.run { em.persist(gone) } }
            jdbc.update("insert into contract_label (id, name) values (?, ?)", ContractDatabase.bind(ids.next()), gone.code)
            jdbc.update("insert into contract_label (id, name) values (?, ?)", ContractDatabase.bind(ids.next()), kept.code)
            deletions.seen.clear()

            inTenant { unitOfWork.run { em.remove(em.find(ContractNote::class.java, gone.id)) } }

            assertEquals(listOf(gone.id), deletions.seen.toList())
            assertEquals(0, count("contract_label", "name = '${gone.code}'"))
            assertEquals(1, count("contract_label", "name = '${kept.code}'"))
        }

        @Test
        fun `a deletion that a flush already executed still goes to the handlers`() {
            val gone = note()
            inTenant { unitOfWork.run { em.persist(gone) } }
            jdbc.update("insert into contract_label (id, name) values (?, ?)", ContractDatabase.bind(ids.next()), gone.code)
            deletions.seen.clear()

            inTenant {
                unitOfWork.run {
                    em.remove(em.find(ContractNote::class.java, gone.id))
                    // The query flushes the delete: the note is out of the persistence context before the unit of work looks.
                    em.createQuery("select count(n) from ContractNote n", Long::class.javaObjectType).singleResult
                }
            }

            assertEquals(listOf(gone.id), deletions.seen.toList())
            assertEquals(0, count("contract_label", "name = '${gone.code}'"))
        }

        @Test
        fun `what a handler deleted goes down with the failed work, and a unit of work that deletes nothing calls no handler`() {
            val doomed = note()
            inTenant { unitOfWork.run { em.persist(doomed) } }
            jdbc.update("insert into contract_label (id, name) values (?, ?)", ContractDatabase.bind(ids.next()), doomed.code)
            deletions.seen.clear()

            assertFailsWith<IllegalStateException> {
                inTenant {
                    unitOfWork.run {
                        em.remove(em.find(ContractNote::class.java, doomed.id))
                        error("the use case failed")
                    }
                }
            }
            inTenant { unitOfWork.run { em.persist(note()) } }

            assertEquals(1, count("contract_label", "name = '${doomed.code}'"))
            assertEquals(
                1,
                jdbc.queryForObject("select count(*) from contract_note where id = ?", Int::class.java, ContractDatabase.bind(doomed.id)),
            )
            assertEquals(emptyList(), deletions.seen.toList())
        }

        companion object {
            @JvmStatic
            @DynamicPropertySource
            fun database(registry: DynamicPropertyRegistry) = ContractDatabase.register(registry)
        }
    }
